package org.streamcollab.unit.transport;

import java.net.InetAddress;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.TransportEvent.MessageReceived;
import org.streamcollab.shared.transport.internal.*;

public final class UdpReceiveWorkerCheck {
    public static void main(String[] args) throws Exception {
        var address = InetAddress.getLoopbackAddress();
        try (var tx = endpoint(address); var rx = endpoint(address); var transport = new UdpTransport()) {
            int stream = transport.openStream("alice", StreamPurpose.CHAT)
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
            byte[] original = new byte[ProtocolLimits.MAX_SEGMENT_DATA_BYTES + 7];
            for (int i = 0; i < original.length; i++) original[i] = (byte) i;
            var parts = Segmenter.segment("m1", 0, original);
            var first = fixture(stream, 10, parts.get(0));
            var second = fixture(stream, 11, parts.get(1));
            var duplicate = fixture(stream, 12, parts.get(1));
            var calls = new AtomicInteger();

            // This fixture accepts only the three exact test datagrams.
            var route = transport.existingRoute("alice", wire -> {
                calls.incrementAndGet();
                if (!Arrays.equals(wire, first) && !Arrays.equals(wire, second)
                        && !Arrays.equals(wire, duplicate)) throw new GeneralSecurityException();
                return Arrays.copyOfRange(wire, PacketHeader.HEADER_SIZE,
                    wire.length - ProtocolLimits.AUTH_TAG_SIZE);
            });
            var worker = new UdpReceiveWorker(rx, (source, session) ->
                source.equals(tx.localAddress()) && session == 7 ? route : null);

            var pending = transport.receive().toCompletableFuture();
            var corrupt = first.clone();
            corrupt[corrupt.length - 1] ^= 1;
            // Exercise rejection deterministically before starting the socket reader.
            check(!worker.route(new DatagramIo.ReceivedDatagram(rx.localAddress(), first)));
            check(calls.get() == 0);
            check(!worker.route(new DatagramIo.ReceivedDatagram(tx.localAddress(), corrupt)));
            check(!pending.isDone());

            var reader = new FutureTask<Void>(() -> { worker.run(); return null; });
            Thread.ofVirtual().start(reader);
            try {
                // Deliver fragment 1 twice, then deliver fragment 0.
                for (byte[] wire : new byte[][] {second, duplicate, first}) {
                    tx.send(wire, rx.localAddress());
                }
                var event = (MessageReceived) pending.get(3, TimeUnit.SECONDS);
                check(event.peerId().equals("alice") && event.streamId() == stream);
                check(event.messageId().equals("m1") && Arrays.equals(event.payload(), original));
                var next = transport.receive().toCompletableFuture();
                transport.close();
                try {
                    next.get(2, TimeUnit.SECONDS);
                    throw new AssertionError("Unexpected second delivery");
                } catch (ExecutionException expected) {
                    check(expected.getCause() instanceof ProtocolException
                        && ((ProtocolException) expected.getCause()).getCode()
                            == ProtocolException.ErrorCode.CANCELLED);
                }
            } finally {
                // Closing the endpoint wakes the blocking socket reader.
                rx.close();
                reader.get(2, TimeUnit.SECONDS);
            }
            System.out.println("PASS: bound source, opener rejection, UDP reassembly, receive and shutdown");
        }
    }

    private static DatagramIo endpoint(InetAddress address) throws Exception {
        return new DatagramIo(new DatagramSocket(new InetSocketAddress(address, 0)),
            ProtocolLimits.MAX_UDP_PAYLOAD_BYTES);
    }

    private static byte[] fixture(int stream, long packet, MessageSegment part) {
        byte[] body = SegmentCodec.encode(part);
        var header = new PacketHeader((byte) 1, PacketType.DATA.getValue(), (byte) 0,
            7, stream, packet, part.streamSequence(), (short) body.length);
        return java.nio.ByteBuffer.allocate(PacketHeader.HEADER_SIZE + body.length
            + ProtocolLimits.AUTH_TAG_SIZE).put(header.toBytes()).put(body).array();
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Receive path check failed");
    }
}
