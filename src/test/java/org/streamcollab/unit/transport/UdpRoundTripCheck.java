package org.streamcollab.unit.transport;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.PacketType;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.protocol.SegmentCodec;

import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;

import org.streamcollab.shared.transport.internal.AckTracker;
import org.streamcollab.shared.transport.internal.DatagramIo;
import org.streamcollab.shared.transport.internal.PacketNumberAllocator;
import org.streamcollab.shared.transport.internal.PeerState;
import org.streamcollab.shared.transport.internal.Reassembler;

public final class UdpRoundTripCheck {
    private static final byte VERSION = 1;
    private static final int SESSION_ID = 123;

    private record TestPacket(
        PacketHeader header,
        byte[] payload
    ) {}

    public static void main(String[] args) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");

        try (
            DatagramIo sender = createEndpoint(loopback);
            DatagramIo receiver = createEndpoint(loopback)
        ) {
            runRoundTrip(sender, receiver);
        }

        System.out.println("ALL CHECKS PASSED");
    }

    private static DatagramIo createEndpoint(
        InetAddress loopback
    ) throws Exception {
        DatagramSocket socket = new DatagramSocket(
            new InetSocketAddress(loopback, 0)
        );

        try {
            // Prevent a broken test from blocking indefinitely.
            socket.setSoTimeout(2000);

            return new DatagramIo(
                socket,
                ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
            );
        } catch (Exception e) {
            socket.close();
            throw e;
        }
    }

    private static void runRoundTrip(
        DatagramIo sender,
        DatagramIo receiver
    ) throws Exception {
        PeerState sendingState = new PeerState("receiver");

        int streamId = sendingState.openNewStream(
            StreamPurpose.CHAT
        );

        byte[] original = new byte[
            ProtocolLimits.MAX_SEGMENT_DATA_BYTES * 2 + 17
        ];

        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) i;
        }

        CompletableFuture<SendReceipt> completion =
            new CompletableFuture<>();

        long startedAt = System.nanoTime();

        sendingState.admitSend(
            streamId,
            "udp-message-1",
            original,
            startedAt,
            TimeUnit.SECONDS.toNanos(30),
            startedAt,
            completion
        );

        var pending = sendingState
            .getSendScheduler()
            .peekNext()
            .message();

        Reassembler reassembler = new Reassembler();
        AckTracker receiverAcks = new AckTracker();

        PacketNumberAllocator receiverPacketNumbers =
            new PacketNumberAllocator();

        /*
         * Deliberately reorder fragments and duplicate fragment 0.
         * Each transmission receives a fresh packet number.
         */
        int[] transmissionOrder = {2, 0, 0, 1};

        int deliveries = 0;

        for (int step = 0; step < transmissionOrder.length; step++) {
            int fragmentIndex = transmissionOrder[step];
            var segment = pending.segments().get(fragmentIndex);

            byte[] segmentBytes = SegmentCodec.encode(segment);

            long packetNumber =
                sendingState.allocatePacketNumber();

            PacketHeader dataHeader = new PacketHeader(
                VERSION,
                PacketType.DATA.getValue(),
                (byte) 0,
                SESSION_ID,
                streamId,
                packetNumber,
                segment.streamSequence(),
                (short) segmentBytes.length
            );

            byte[] dataDatagram = encodeTestPacket(
                dataHeader,
                segmentBytes
            );

            sender.send(dataDatagram, receiver.localAddress());

            /*
             * This test owns all state on one thread.
             * Production I/O workers must report send results
             * back to PeerLoop instead of mutating state directly.
             */
            sendingState.getLossDetector().onPacketSent(
                packetNumber,
                pending,
                fragmentIndex,
                dataDatagram.length,
                System.nanoTime()
            );

            var receivedData = receiver.receive();

            check(
                receivedData.source().equals(sender.localAddress()),
                "Unexpected DATA source."
            );

            TestPacket decodedData =
                decodeTestPacket(receivedData.data());

            check(
                decodedData.header().packetType()
                    == PacketType.DATA.getValue(),
                "Expected a DATA packet."
            );

            check(
                decodedData.header().sessionId() == SESSION_ID
                    && decodedData.header().streamId() == streamId,
                "Unexpected DATA context."
            );

            var receivedSegment = SegmentCodec.decode(
                decodedData.payload()
            );

            check(
                receivedSegment.streamSequence()
                    == decodedData.header().streamSequence(),
                "Header and segment sequence disagree."
            );

            var admission = reassembler.accept(receivedSegment);

            check(
                admission != Reassembler.AdmissionResult.NO_CREDIT,
                "Unexpected receiver backpressure."
            );

            if (step == 2) {
                check(
                    admission == Reassembler.AdmissionResult.DUPLICATE,
                    "Duplicate fragment was not detected."
                );
            }

            /*
             * Test-only plaintext input.
             * Production must authenticate before admission
             * and before updating ACK state.
             */
            receiverAcks.markReceived(
                decodedData.header().packetNumber()
            );

            var completed = reassembler.pollCompletedInOrder();

            if (completed.isPresent()) {
                deliveries++;

                check(
                    Arrays.equals(
                        original,
                        completed.orElseThrow().payload()
                    ),
                    "Reassembled payload differs from the original."
                );
            }

            var snapshot = receiverAcks.snapshot().orElseThrow();
            byte[] ackBytes = snapshot.frame().toBytes();

            PacketHeader ackHeader = new PacketHeader(
                VERSION,
                PacketType.ACK.getValue(),
                (byte) 0,
                SESSION_ID,
                0,
                receiverPacketNumbers.allocate(),
                0,
                (short) ackBytes.length
            );

            receiver.send(
                encodeTestPacket(ackHeader, ackBytes),
                sender.localAddress()
            );

            receiverAcks.onAckSent(snapshot);

            var receivedAck = sender.receive();

            check(
                receivedAck.source().equals(receiver.localAddress()),
                "Unexpected ACK source."
            );

            TestPacket decodedAck =
                decodeTestPacket(receivedAck.data());

            check(
                decodedAck.header().packetType()
                    == PacketType.ACK.getValue(),
                "Expected an ACK packet."
            );

            check(
                decodedAck.header().sessionId() == SESSION_ID,
                "Unexpected ACK session."
            );

            /*
             * Bypass authentication only inside this loopback test.
             * The production path must call security.open() first.
             */
            sendingState.onAuthenticatedAck(
                AckFrame.fromBytes(decodedAck.payload())
            );

            // ACK-only packets must not trigger another ACK.
            check(
                !receiverAcks.hasPendingAck(),
                "Unexpected ACK request after ACK transmission."
            );

            if (step < transmissionOrder.length - 1) {
                check(
                    !completion.isDone(),
                    "Send completed before all fragments arrived."
                );
            }
        }

        SendReceipt receipt = completion.get(
            2,
            TimeUnit.SECONDS
        );

        check(
            receipt.messageId().equals("udp-message-1"),
            "Wrong send receipt."
        );

        check(deliveries == 1, "Message must be delivered exactly once.");

        check(
            sendingState.pendingMessageCount() == 0,
            "Pending message leaked."
        );

        check(
            sendingState.getLossDetector().trackedPacketCount() == 0,
            "Packet tracking leaked."
        );

        check(
            sendingState.getSendScheduler().size() == 0,
            "Scheduler entries leaked."
        );

        System.out.println("PASS: DATA crosses real UDP sockets");
        System.out.println("PASS: reordered and duplicate fragments");
        System.out.println("PASS: ACK crosses real UDP sockets");
        System.out.println("PASS: send completion and cleanup");
    }

    /*
     * Test-only framing: header followed by plaintext.
     * This is NOT the encrypted production wire format.
     */
    private static byte[] encodeTestPacket(
        PacketHeader header,
        byte[] payload
    ) {
        check(
            Short.toUnsignedInt(header.payLoadLength()) == payload.length,
            "Header payload length mismatch."
        );

        int length = PacketHeader.HEADER_SIZE + payload.length;

        check(
            length <= ProtocolLimits.MAX_UDP_PAYLOAD_BYTES,
            "Test datagram is too large."
        );

        return ByteBuffer.allocate(length)
            .put(header.toBytes())
            .put(payload)
            .array();
    }

    private static TestPacket decodeTestPacket(byte[] datagram) {
        check(
            datagram.length >= PacketHeader.HEADER_SIZE,
            "Truncated packet header."
        );

        PacketHeader header = PacketHeader.fromBytes(datagram);

        check(header.version() == VERSION, "Unsupported test version.");
        check(header.flags() == 0, "Unexpected test flags.");

        PacketType.fromByte(header.packetType());

        int payloadLength =
            Short.toUnsignedInt(header.payLoadLength());

        check(
            datagram.length
                == PacketHeader.HEADER_SIZE + payloadLength,
            "Datagram length does not match its header."
        );

        byte[] payload = Arrays.copyOfRange(
            datagram,
            PacketHeader.HEADER_SIZE,
            datagram.length
        );

        return new TestPacket(header, payload);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}