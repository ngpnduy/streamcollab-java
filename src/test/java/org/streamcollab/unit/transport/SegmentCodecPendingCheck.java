package org.streamcollab.unit.transport;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.protocol.SegmentCodec;
import org.streamcollab.shared.transport.ReliableTransport.DeliveryStatus;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.internal.PendingMessage;
import org.streamcollab.shared.transport.internal.Segmenter;

public final class SegmentCodecPendingCheck {
    public static void main(String[] args) {
        byte[] payload = new byte[
            ProtocolLimits.MAX_SEGMENT_DATA_BYTES * 2 + 17
        ];

        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) i;
        }

        var segments = Segmenter.segment("message-1", 0, payload);

        // Encode/decode each egment
        for (MessageSegment original : segments) {
            byte[] encoded = SegmentCodec.encode(original);
            MessageSegment decoded = SegmentCodec.decode(encoded);

            check(
                encoded.length <= ProtocolLimits.MAX_PACKET_PLAINTEXT_BYTES,
                "Encoded segment exceeds packet limits."
            );

            check(
                original.messageId().equals(decoded.messageId())
                && original.firstSequence() == decoded.firstSequence()
                && original.fragmentIndex() == decoded.fragmentIndex()
                && original.fragmentCount() == decoded.fragmentCount()
                && original.totalMessageBytes() == decoded.totalMessageBytes()
                && Arrays.equals(original.data(), decoded.data()), 
                "Codec round-trip mismatch."
            );
        }

        System.out.println("PASS: segment codec round-trip");

        byte[] valid = SegmentCodec.encode(segments.get(0));

        expectInvalid(() -> SegmentCodec.decode(Arrays.copyOf(valid, valid.length - 1)));

        expectInvalid(() -> SegmentCodec.decode(
            Arrays.copyOf(valid, valid.length + 1)
        ));

        byte[] badIdLength = valid.clone();
        badIdLength[0] = (byte) 0xff;
        badIdLength[1] = (byte) 0xff;

        expectInvalid(() -> SegmentCodec.decode(badIdLength));

        // the first two bytes contain ID length, the third byte contains ID head
        byte[] badUtf8 = valid.clone();
        badUtf8[2] = (byte) 0xff;

        expectInvalid(() -> SegmentCodec.decode(badUtf8));

        System.out.println("PASS: malformed segments rejected");

        CompletableFuture<SendReceipt> result = new CompletableFuture<>();

        // fake time to test without sleep()
        long startedAt = 1000;
        long timeout = TimeUnit.SECONDS.toNanos(1);

        PendingMessage pending = new PendingMessage(
            1, segments, startedAt, timeout, result
        );

        check(!result.isDone(), "Send completed before ACK.");

        check(pending.acknowledge(2), "First ACK must be new.");
        check(!pending.acknowledge(2), "Duplicate ACK counted twice.");
        check(!pending.allAcknowledged(), "Message completed too soon.");

        pending.acknowledge(0);
        check(!result.isDone(), "Send completed with missing fragment.");

        pending.acknowledge(1);
        check(pending.allAcknowledged(), "All fragments should be ACKed.");

        check(!result.isDone(), "Future completed before owner cleanup.");

        pending.succeed();

        check(
            result.join().status() == DeliveryStatus.PEER_RECEIVED,
            "Unexpected receipt status."
        );

        System.out.println("PASS: ACK tracking and send completion");

        CompletableFuture<SendReceipt> timeoutResult =
            new CompletableFuture<>();

        PendingMessage expiring = new PendingMessage(
            1, segments, startedAt, timeout, timeoutResult
        );

        check(
            !expiring.isExpired(startedAt + timeout - 1),
            "Message expired too early."
        );

        check(
            expiring.isExpired(startedAt + timeout),
            "Deadline was not detected."
        );

        expiring.fail(new IllegalStateException("Test timeout"));

        check(
            timeoutResult.isCompletedExceptionally(),
            "Failure did not reach the future."
        );

        System.out.println("PASS: deadline and exceptional completion");
        System.out.println("ALL CHECKS PASSED");
    }


    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void expectInvalid(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }

        throw new AssertionError("Invalid input was accepted.");
    }
}
