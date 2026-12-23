package org.streamcollab.unit.transport;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.*;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.internal.*;
import static org.streamcollab.unit.transport.UdpAckOnlyCheck.*;

public final class BoundSessionCheck {
    static final class Feedback implements TransportFeedback {
        final AtomicInteger losses = new AtomicInteger();
        final AtomicInteger acks = new AtomicInteger();
        private final java.util.HashMap<Long, Integer> inFlight = new java.util.HashMap<>();

        public int allowedBytes(long now, long flight) {
            long expected = inFlight.values().stream().mapToLong(Integer::longValue).sum();
            check(flight == expected, "Controller and transport disagree about in-flight bytes");
            return 1200;
        }
        public void sent(Packet packet) {
            check(inFlight.put(packet.number(), packet.wireBytes()) == null, "Duplicate send sample");
        }
        public void discarded(Packet packet) { remove(packet); }
        public void pathReset() { inFlight.clear(); }
        private void remove(Packet packet) {
            check(java.util.Objects.equals(inFlight.remove(packet.number()), packet.wireBytes()), "Double release");
        }
        public void lost(Packet packet) { remove(packet); losses.incrementAndGet(); }
        public void acknowledged(Packet packet, long received, boolean late) {
            if (!late) remove(packet);
            acks.incrementAndGet();
        }
    }

    static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(8, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        var pair = new org.streamcollab.fixtures.MockTransportPair("client", "server");
        int mockStream = await(pair.client().openStream("server", StreamPurpose.CHAT));
        var pendingReceive = pair.server().receive();
        await(pair.client().send("server", mockStream, "mock", new byte[]{7}, Instant.now().plusSeconds(1)));
        check(await(pendingReceive) instanceof TransportEvent.MessageReceived m && m.payload()[0] == 7,
            "Shared mock transport contract");
        await(pair.client().closePeer("server", "finished"));

        try (var a = endpoint(); var b = endpoint();
             var aw = new UdpSendWorker(a, 8); var bw = new UdpSendWorker(b, 8);
             var alice = new UdpTransport(); var bob = new UdpTransport()) {
            var controller = new Feedback();
            var resetId = new AtomicInteger(-1);
            var release = new AtomicBoolean();
            var fileId = new AtomicInteger(-1);
            var reordered = new CountDownLatch(1);
            var ar = await(alice.bindPeer("B", 7, true, UdpAckOnlyCheck::testSeal,
                UdpAckOnlyCheck::testOpen, aw.createPort(b.localAddress()), controller));
            var br = await(bob.bindPeer("A", 7, false, UdpAckOnlyCheck::testSeal, wire -> {
                var header = PacketHeader.fromBytes(wire);
                if (header.streamId() == resetId.get()) throw new GeneralSecurityException("Simulated outage");
                if (header.streamId() == fileId.get()) {
                    if (header.streamSequence() == 0 && !release.get())
                        throw new GeneralSecurityException("Simulated missing first fragment");
                    if (header.streamSequence() > 0) reordered.countDown();
                }
                return testOpen(wire);
            }, bw.createPort(a.localAddress()), new Feedback()));
            var readA = startReader(a, b, ar);
            var readB = startReader(b, a, br);
            try {
                int file = await(alice.openStream("B", StreamPurpose.FILE));
                int chat = await(bob.openStream("A", StreamPurpose.CHAT));
                check(file % 2 == 1 && chat % 2 == 0, "Initiator parity");
                fileId.set(file);
                byte[] data = new byte[2100];
                new java.util.Random(42).nextBytes(data);
                var transfer = alice.send("B", file, "file", data, Instant.now().plusSeconds(15));
                check(reordered.await(4, TimeUnit.SECONDS), "Later fragments must reach the receiver");
                await(alice.send("B", chat, "chat", new byte[]{42}, Instant.now().plusSeconds(5)));
                var first = (TransportEvent.MessageReceived) await(bob.receive());
                check(first.purpose() == StreamPurpose.CHAT && first.messageId().equals("chat") && !transfer.toCompletableFuture().isDone(), "Independent chat");
                release.set(true);
                await(transfer);
                var second = (TransportEvent.MessageReceived) await(bob.receive());
                check(second.purpose() == StreamPurpose.FILE && Arrays.equals(second.payload(), data), "File reassembly");
                await(alice.closeStream("B", file));
                check(await(bob.receive()) instanceof TransportEvent.StreamClosed c && c.streamId() == file,
                    "Expected a single file delivery followed by close");
                // Withhold every chat packet until its deadline expires and the sender resets the stream.
                resetId.set(chat);
                try {
                    await(alice.send("B", chat, "timeout", new byte[]{0}, Instant.now().plusSeconds(1)));
                    throw new AssertionError("Expected deadline expiry");
                } catch (ExecutionException expected) {
                    check(expected.getCause() instanceof ProtocolException e
                        && e.getCode() == ProtocolException.ErrorCode.TIMEOUT, "Wrong timeout reason");
                }
                check(await(bob.receive()) instanceof TransportEvent.StreamClosed c && c.streamId() == chat,
                    "Remote reset missing");
                int reopened = await(alice.openStream("B", StreamPurpose.CHAT));
                await(alice.send("B", reopened, "after-reset", new byte[]{1}, Instant.now().plusSeconds(3)));
                check(await(bob.receive()) instanceof TransportEvent.MessageReceived m
                    && m.messageId().equals("after-reset"), "Session must survive an application stream reset");
                check(controller.losses.get() > 0 && controller.acks.get() > 0, "Controller feedback");
                System.out.println("PASS: stream negotiation, file loss/reordering, independent chat, recovery and close");
            } finally {
                alice.close(); bob.close(); aw.close(); bw.close();
                readA.get(2, TimeUnit.SECONDS); readB.get(2, TimeUnit.SECONDS);
            }
        }
    }

    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
