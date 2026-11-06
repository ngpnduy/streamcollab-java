package org.streamcollab.unit.transport;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.AckFrame.AckRange;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.protocol.SegmentCodec;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.internal.PeerState;

public final class PacketAckCheck {
    public static void main(String[] args) {
        PeerState state = new PeerState("server");
        int streamId = state.openNewStream(StreamPurpose.CHAT);

        byte[] payload = new byte[] {1, 2, 3};
        CompletableFuture<SendReceipt> result =
            new CompletableFuture<>();

        state.admitSend(
            streamId,
            "m1",
            payload,
            0,
            10_000,
            0,
            result
        );

        var scheduler = state.getSendScheduler();
        var scheduled = scheduler.peekNext();
        var message = scheduled.message();
        var detector = state.getLossDetector();

        int wireBytes =
            PacketHeader.HEADER_SIZE
                + SegmentCodec.encode(scheduled.segment()).length
                + ProtocolLimits.AUTH_TAG_SIZE;

        // simulate the first time sent successfully
        detector.onPacketSent(
            10, message, 0, wireBytes, 100
        );
        scheduler.removeHead(scheduled);

        check(
            detector.inFlightBytes() == wireBytes,
            "Incorrect initial in-flight bytes."
        );

        // packet 10 timeout
        var lost = detector.detectTimeouts(600, 500);

        check(lost.size() == 1, "Expected one lost packet.");
        check(detector.inFlightBytes() == 0, "Loss accounting failed.");

        check(
            detector.detectTimeouts(700, 500).isEmpty(),
            "The same packet was reported lost twice."
        );

        check(!result.isDone(), "Loss completed message incorrectly.");

        // simulate retry successfully, use new packet number
        detector.onPacketSent(
            11, message, 0, wireBytes, 700
        );

        // ACK comes late for the original packet, haven't retried ACK packet yet
        var acked = state.onAuthenticatedAck(
            new AckFrame(List.of(new AckRange(10, 10)), 0)
        );

        check(acked.size() == 1, "Late ACK was not recognized.");

        check(
            !acked.get(0).wasInFlight(),
            "Late ACK incorrectly treated as in-flight."
        );

        check(result.isDone(), "Late ACK did not complete message.");
        check(result.join().messageId().equals("m1"), "Wrong receipt.");

        check(
            state.pendingMessageCount() == 0,
            "Pending message leaked."
        );

        check(
            detector.trackedPacketCount() == 0,
            "Packet tracking leaked after completion."
        );

        check(
            detector.inFlightBytes() == 0,
            "In-flight bytes leaked after cleanup."
        );

        // repeated ACK has no effect
        check(
            state.onAuthenticatedAck(
                new AckFrame(List.of(new AckRange(10, 11)), 0)
            ).isEmpty(),
            "Duplicate ACK was processed again."
        );

        // ACK for untracked packet also cannot create new receipt
        check(
            state.onAuthenticatedAck(
                new AckFrame(List.of(new AckRange(999, 999)), 0)
            ).isEmpty(),
            "Unknown packet ACK affected state."
        );

        System.out.println("PASS: packet tracking");
        System.out.println("PASS: loss reported once");
        System.out.println("PASS: late ACK");
        System.out.println("PASS: duplicate and unknown ACK ignored");
        System.out.println("PASS: completion cleanup");
        System.out.println("ALL CHECKS PASSED");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}