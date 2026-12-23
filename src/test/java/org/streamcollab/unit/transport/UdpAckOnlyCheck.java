package org.streamcollab.unit.transport;

import java.net.*;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.ReliableTransport.*;
import org.streamcollab.shared.transport.TransportEvent.MessageReceived;
import org.streamcollab.shared.transport.internal.*;

public final class UdpAckOnlyCheck {
    public static void main(String[] args) throws Exception {
        try (var a = endpoint(); var b = endpoint();
             var aw = new UdpSendWorker(a, 4); var bw = new UdpSendWorker(b, 4);
             var alice = new UdpTransport(); var bob = new UdpTransport()) {
            int stream = alice.openStream("bob", StreamPurpose.CHAT).toCompletableFuture().get(2, TimeUnit.SECONDS);
            int remote = bob.openStream("alice", StreamPurpose.CHAT).toCompletableFuture().get(2, TimeUnit.SECONDS);
            check(stream == remote, "Expected matching pre-opened stream IDs");
            var ackCount = new AtomicInteger();
            var sawZero = new CountDownLatch(1);
            var dropReopen = new java.util.concurrent.atomic.AtomicBoolean();
            var dropped = new CountDownLatch(1);
            var ar = alice.existingRoute("bob", wire -> {
                if (PacketHeader.fromBytes(wire).packetType() != PacketType.ACK.getValue())
                    throw new GeneralSecurityException("Expected ACK");
                ackCount.incrementAndGet();
                var plain = testOpen(wire);
                int credit = AckFrame.fromBytes(plain).receiverCredit();
                if (credit == 0) sawZero.countDown();
                if (credit > 0 && dropReopen.compareAndSet(true, false)) {
                    dropped.countDown();
                    throw new GeneralSecurityException("Simulated lost credit update");
                }
                return plain;
            });
            var br = bob.existingRoute("alice", wire -> {
                if (PacketHeader.fromBytes(wire).packetType() != PacketType.DATA.getValue())
                    throw new GeneralSecurityException("Expected DATA");
                return testOpen(wire);
            });
            ar.loop().attachSender(7, UdpAckOnlyCheck::testSeal, aw.createPort(b.localAddress()),
                () -> ProtocolLimits.MAX_UDP_PAYLOAD_BYTES).toCompletableFuture().get(2, TimeUnit.SECONDS);
            // Bob may send ACK-only traffic even when its DATA budget is zero.
            br.loop().attachSender(7, UdpAckOnlyCheck::testSeal, bw.createPort(a.localAddress()),
                () -> 0).toCompletableFuture().get(2, TimeUnit.SECONDS);

            var readA = startReader(a, b, ar);
            var readB = startReader(b, a, br);
            try {
                byte[] bytes = new byte[ProtocolLimits.MAX_SEGMENT_DATA_BYTES + 7];
                for (int i = 0; i < bytes.length; i++) bytes[i] = (byte)i;
                var incoming = bob.receive().toCompletableFuture();
                var receipt = alice.send("bob", stream, "m1", bytes, java.time.Instant.now().plusSeconds(5))
                    .toCompletableFuture().get(6, TimeUnit.SECONDS);
                var event = (MessageReceived) incoming.get(2, TimeUnit.SECONDS);
                check(ackCount.get() > 0, "No ACK arrived over UDP");
                check(receipt.status() == DeliveryStatus.PEER_RECEIVED && receipt.messageId().equals("m1"),
                    "Wrong transport receipt");
                check(event.peerId().equals("alice") && event.streamId() == stream
                    && event.messageId().equals("m1") && Arrays.equals(event.payload(), bytes), "Wrong delivery");
                System.out.println("PASS: UDP ACK completes send with zero reverse DATA budget");

                // Fill the application event queue without consuming its messages.
                for (int i = 0; i < 64; i++) {
                    alice.send("bob", stream, "fill-" + i, new byte[]{1},
                        java.time.Instant.now().plusSeconds(6)).toCompletableFuture().get(6, TimeUnit.SECONDS);
                }
                check(sawZero.await(2, TimeUnit.SECONDS), "Receiver did not advertise zero credit");
                var blocked = alice.send("bob", stream, "resume", new byte[]{2},
                    java.time.Instant.now().plusSeconds(8)).toCompletableFuture();
                try {
                    blocked.get(150, TimeUnit.MILLISECONDS);
                    throw new AssertionError("New DATA passed a zero window");
                } catch (TimeoutException expected) {
                    // The message stays pending while Bob's consumer is paused.
                }
                dropReopen.set(true);
                bob.receive().toCompletableFuture().get(2, TimeUnit.SECONDS);
                check(dropped.await(2, TimeUnit.SECONDS), "Missing reopening advertisement");
                check(blocked.get(5, TimeUnit.SECONDS).messageId().equals("resume"),
                    "Credit refresh did not resume DATA");
                System.out.println("PASS: slow consumer, zero window and lost reopening ACK");
            } finally {
                alice.close(); bob.close(); aw.close(); bw.close();
                readA.get(2, TimeUnit.SECONDS); readB.get(2, TimeUnit.SECONDS);
            }
        }
    }

    // Loopback framing fixture only; production injects the session security implementation.
    static byte[] testSeal(PacketHeader header, byte[] plain) {
        return ByteBuffer.allocate(PacketHeader.HEADER_SIZE + plain.length + ProtocolLimits.AUTH_TAG_SIZE)
            .put(header.toBytes()).put(plain).array();
    }

    static byte[] testOpen(byte[] wire) {
        return Arrays.copyOfRange(wire, PacketHeader.HEADER_SIZE, wire.length - ProtocolLimits.AUTH_TAG_SIZE);
    }

    static FutureTask<Void> startReader(DatagramIo local, DatagramIo remote, UdpReceiveWorker.Route route) {
        var worker = new UdpReceiveWorker(local, (source, session) ->
            source.equals(remote.localAddress()) && session == 7 ? route : null);
        var task = new FutureTask<Void>(() -> { worker.run(); return null; });
        Thread.ofVirtual().start(task);
        return task;
    }

    static DatagramIo endpoint() throws Exception {
        return new DatagramIo(new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)),
            ProtocolLimits.MAX_UDP_PAYLOAD_BYTES);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
