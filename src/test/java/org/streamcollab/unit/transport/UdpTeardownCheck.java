package org.streamcollab.unit.transport;

import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.ReliableTransport.*;
import org.streamcollab.shared.transport.internal.*;
import org.streamcollab.client.app.SecureUdpBinding;
import org.streamcollab.shared.security.*;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministically closes the worker between the owner's open check and its offer. */
public final class UdpTeardownCheck {
    static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    static DatagramIo endpoint() throws Exception {
        return new DatagramIo(new DatagramSocket(new InetSocketAddress("127.0.0.1", 0)), ProtocolLimits.MAX_UDP_PAYLOAD_BYTES);
    }
    // Unit fixture only; these bytes are deliberately not an encrypted datagram.
    static byte[] seal(PacketHeader header, byte[] plain) {
        return new byte[PacketHeader.HEADER_SIZE + plain.length + ProtocolLimits.AUTH_TAG_SIZE];
    }
    static void waitFor(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test barrier timed out"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    static void failed(CompletableFuture<?> future, ProtocolException.ErrorCode code) throws Exception {
        try { future.get(3, TimeUnit.SECONDS); throw new AssertionError("Send unexpectedly succeeded"); }
        catch (ExecutionException failure) {
            check(failure.getCause() instanceof ProtocolException problem && problem.getCode() == code, "Wrong terminal reason: " + failure.getCause());
        }
    }
    static void closedData() throws Exception {
        try (var sink = endpoint(); var worker = new UdpSendWorker(endpoint(), 2)) {
            var state = new PeerState("peer");
            int stream = state.openNewStream(StreamPurpose.CHAT);
            var pending = new CompletableFuture<SendReceipt>();
            long now = System.nanoTime();
            state.admitSend(stream,"pending",new byte[]{1},now,TimeUnit.SECONDS.toNanos(10),now,pending);
            var dispatcher = new PeerDispatcher(state, 7, UdpTeardownCheck::seal);
            var port = worker.createPort(sink.localAddress());
            worker.close(); worker.termination().toCompletableFuture().get(3,TimeUnit.SECONDS);
            check(!dispatcher.tryDispatch(port,1200),"Closed worker accepted DATA");
            check(!dispatcher.hasWriteInProgress() && port.pollResult() == null,"Rejected DATA reserved an I/O result");
            check(!pending.isDone() && state.pendingMessageCount() == 1,"Rejected DATA silently completed or lost pending send");
            dispatcher.close(); state.closeAll(new ProtocolException(ProtocolException.ErrorCode.CANCELLED,"test shutdown",false));
            failed(pending,ProtocolException.ErrorCode.CANCELLED);
        }
        System.out.println("PASS: closed worker rejects DATA without exception or false completion");
    }
    static void closedAck() throws Exception {
        try (var sink = endpoint(); var worker = new UdpSendWorker(endpoint(), 2)) {
            var state = new PeerState("peer");
            state.getAckTracker().updateReceiverCredit(1);
            var dispatcher = new PeerDispatcher(state,7,UdpTeardownCheck::seal);
            var port = worker.createPort(sink.localAddress());
            worker.close(); worker.termination().toCompletableFuture().get(3,TimeUnit.SECONDS);
            dispatcher.dispatchNext(port,1200,System.nanoTime());
            check(!dispatcher.hasWriteInProgress() && port.pollResult() == null,"Rejected ACK leaked write reservation");
            check(state.getAckTracker().hasPendingAck(),"Rejected ACK was recorded as sent");
            dispatcher.close();
        }
        System.out.println("PASS: closed worker rejects ACK without exception or false acknowledgement");
    }
    static void ownerRace() throws Exception {
        var gate = new CountDownLatch(1); var resume = new CountDownLatch(1);
        var unexpected = new AtomicReference<Throwable>();
        var loop = new PeerLoop("peer",8);
        var owner = Thread.ofPlatform().daemon(true).uncaughtExceptionHandler((thread,failure)->unexpected.set(failure)).unstarted(loop::run);
        try (var sink = endpoint(); var worker = new UdpSendWorker(endpoint(),2)) {
            owner.start();
            int stream = loop.openStream(StreamPurpose.CHAT).toCompletableFuture().get(3,TimeUnit.SECONDS);
            var pending = new CompletableFuture<SendReceipt>();
            loop.enqueueSend(stream,"pending-at-close",new byte[]{1},Instant.now().plusSeconds(10),pending);
            loop.attachSender(7,UdpTeardownCheck::seal,worker.createPort(sink.localAddress()),()->{
                gate.countDown();waitFor(resume);return 1200;
            }).toCompletableFuture().get(3,TimeUnit.SECONDS);
            waitFor(gate); // processSendResult has seen an OPEN worker; dispatchNext has not run.
            worker.close(); worker.termination().toCompletableFuture().get(3,TimeUnit.SECONDS);
            resume.countDown();
            owner.join(3000);
            check(!owner.isAlive(),"Peer loop did not stop after endpoint closure");
            check(unexpected.get() == null,"Uncaught teardown failure: " + unexpected.get());
            failed(pending,ProtocolException.ErrorCode.IO_ERROR);
            failed(loop.shutdown().toCompletableFuture(),ProtocolException.ErrorCode.IO_ERROR);
        } finally {
            resume.countDown();loop.shutdown();owner.join(3000);
        }
        System.out.println("PASS: close between isOpen and dispatch stops owner and fails pending send without uncaught exception");
    }
    static void bindingOrder() throws Exception {
        var gate = new CountDownLatch(1); var resume = new CountDownLatch(1);
        byte[] secret = UdpSessionCrypto.newSessionSecret();
        try (var sink = endpoint()) {
            var binding = SecureUdpBinding.fromVerifiedEndpoint("peer",
                new DatagramSocket(new InetSocketAddress("127.0.0.1",0)),
                (InetSocketAddress)sink.localAddress(),7,"teardown-fixture",secret,PeerRole.CLIENT,
                (now,flight)->{gate.countDown();waitFor(resume);return 1200;});
            java.util.Arrays.fill(secret,(byte)0);
            try {
                waitFor(gate); // owner is about to call the real crypto sealer
                binding.close();
                check(!binding.termination().toCompletableFuture().isDone(),"Keys/resources closed before peer owner stopped");
                resume.countDown();
                binding.termination().toCompletableFuture().get(3,TimeUnit.SECONDS);
                binding.close();
                binding.termination().toCompletableFuture().get(3,TimeUnit.SECONDS);
            } finally { resume.countDown();binding.close(); }
        } finally { java.util.Arrays.fill(secret,(byte)0); }
        System.out.println("PASS: real crypto remains alive through in-flight dispatch and binding close is idempotent");
    }
    static void unexpectedFailure() throws Exception {
        var bug = new IllegalStateException("intentional test sealer bug");
        var uncaught = new AtomicReference<Throwable>();
        var loop = new PeerLoop("peer",8);
        var owner = Thread.ofPlatform().daemon(true).uncaughtExceptionHandler((thread,failure)->uncaught.set(failure)).unstarted(loop::run);
        try (var sink = endpoint(); var worker = new UdpSendWorker(endpoint(),2)) {
            owner.start();
            int stream = loop.openStream(StreamPurpose.CHAT).toCompletableFuture().get(3,TimeUnit.SECONDS);
            var pending = new CompletableFuture<SendReceipt>();
            loop.enqueueSend(stream,"unexpected-failure",new byte[]{1},Instant.now().plusSeconds(10),pending);
            loop.attachSender(7,(header,plain)->{throw bug;},worker.createPort(sink.localAddress()),()->1200)
                .toCompletableFuture().get(3,TimeUnit.SECONDS);
            owner.join(3000);
            check(!owner.isAlive() && uncaught.get()==bug,"Programming error was swallowed");
            for (var completion : java.util.List.of(pending,loop.shutdown().toCompletableFuture())) {
                try { completion.get(3,TimeUnit.SECONDS);throw new AssertionError("Bug incorrectly reported success"); }
                catch (ExecutionException expected) { check(expected.getCause()==bug,"Unexpected failure was masked"); }
            }
        } finally {loop.shutdown();owner.join(3000);}
        System.out.println("PASS: unexpected owner errors still surface and fail pending operations");
    }
    public static void main(String[] args) throws Exception {
        closedData();closedAck();ownerRace();bindingOrder();unexpectedFailure();
    }
}
