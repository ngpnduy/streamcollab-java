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

public final class RetrySchedulingCheck {
    public static void main(String[] args) {
        testLateAckCancelsRetry();
        testRetryLimit();

        System.out.println("ALL CHECKS PASSED");
    }

    private static void testLateAckCancelsRetry() {
        PeerState state = new PeerState("server");
        int streamId = state.openNewStream(StreamPurpose.CHAT);

        CompletableFuture<SendReceipt> result =
            new CompletableFuture<>();

        state.admitSend(
            streamId,
            "m1",
            new byte[] {1, 2, 3},
            0,
            100_000,
            0,
            result
        );

        var scheduler = state.getSendScheduler();
        var original = scheduler.peekNext();

        int wireBytes =
            PacketHeader.HEADER_SIZE
                + SegmentCodec.encode(original.segment()).length
                + ProtocolLimits.AUTH_TAG_SIZE;

        // simulate first packet is sent successfully
        state.getLossDetector().onPacketSent(
            10,
            original.message(),
            original.fragmentIndex(),
            wireBytes,
            100
        );

        scheduler.removeHead(original);

        check(scheduler.size() == 0, "Original segment still queued.");

        // RTO - 500, packet sent at 100, timeout at 600
        var lost = state.onTimer(600, 500, 10);

        check(lost.size() == 1, "Expected one timeout.");
        check(scheduler.size() == 1, "Retry was not queued.");
        check(state.waitingRetryCount() == 0, "Accepted retry still waiting.");
        check(!result.isDone(), "Retry incorrectly completed send.");

        var retry = scheduler.peekNext();

        check(
            retry.message() == original.message(),
            "Retry must reference the same PendingMessage."
        );

        check(
            retry.segment().streamSequence()
                == original.segment().streamSequence(),
            "Retry changed logical sequence."
        );

        // Scan again mustn't add another retry
        check(
            state.onTimer(700, 500, 10).isEmpty(),
            "Same packet reported lost twice."
        );

        check(scheduler.size() == 1, "Duplicate retry was queued.");

        // ACK of original packet arrive before retry is sent
        state.onAuthenticatedAck(
            new AckFrame(List.of(new AckRange(10, 10)), 0)
        );

        check(result.isDone(), "Late ACK did not complete send.");
        check(result.join().messageId().equals("m1"), "Wrong receipt.");
        check(scheduler.size() == 0, "Late ACK did not remove retry.");
        check(state.waitingRetryCount() == 0, "Retry state leaked.");

        System.out.println("PASS: timeout queues one retry");
        System.out.println("PASS: late ACK cancels queued retry");
    }

    private static void testRetryLimit() {
        PeerState state = new PeerState("server");
        int streamId = state.openNewStream(StreamPurpose.FILE);

        CompletableFuture<SendReceipt> result =
            new CompletableFuture<>();

        state.admitSend(
            streamId,
            "m2",
            new byte[] {9},
            0,
            100_000,
            0,
            result
        );

        var scheduler = state.getSendScheduler();
        var original = scheduler.peekNext();

        int wireBytes =
            PacketHeader.HEADER_SIZE
                + SegmentCodec.encode(original.segment()).length
                + ProtocolLimits.AUTH_TAG_SIZE;

        state.getLossDetector().onPacketSent(
            20, original.message(), 0, wireBytes, 100
        );
        scheduler.removeHead(original);

        // only allow scheduling retry once
        state.onTimer(600, 500, 1);

        var retry = scheduler.peekNext();
        check(retry != null, "First retry was not scheduled.");

        // simulate retry is sent, use new packet number
        state.getLossDetector().onPacketSent(
            21, retry.message(), 0, wireBytes, 700
        );
        scheduler.removeHead(retry);

        // Retry is also lost. Cannot schedule twice
        state.onTimer(1200, 500, 1);

        check(
            result.isCompletedExceptionally(),
            "Retry exhaustion did not fail send."
        );

        check(state.getStream(streamId) == null, "Stream was not closed.");
        check(state.pendingMessageCount() == 0, "Pending state leaked.");
        check(state.pendingBytes() == 0, "Pending bytes leaked.");
        check(scheduler.size() == 0, "Scheduler leaked.");
        check(state.waitingRetryCount() == 0, "Waiting retry leaked.");

        check(
            state.getLossDetector().trackedPacketCount() == 0,
            "Packet tracking leaked."
        );

        System.out.println("PASS: retry limit and cleanup");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}