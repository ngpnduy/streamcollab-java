package org.streamcollab.unit.transport;

import java.util.concurrent.CompletableFuture;

import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolException.ErrorCode;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.internal.PeerState;

public final class SendAdmissionCheck {
    public static void main(String[] args) {
        PeerState state = new PeerState("server");

        int streamId = state.openNewStream(StreamPurpose.CHAT);

        byte[] payload = new byte[2500];

        long start = 100;
        long timeout = 1000;

        CompletableFuture<SendReceipt> result =
            new CompletableFuture<>();

        state.admitSend(
            streamId, "m1", payload,
            start, timeout, start,
            result
        );

        check(!result.isDone(), "Admission completed send too early.");
        check(state.pendingMessageCount() == 1, "Missing pending message.");
        check(state.pendingBytes() == payload.length, "Wrong byte count.");

        var scheduler = state.getSendScheduler();

        check(scheduler.size() == 3, "Expected three queued segments.");

        var message = scheduler.peekNext().message();

        state.onSegmentAcknowledged(message, 0);
        state.onSegmentAcknowledged(message, 0);

        check(!result.isDone(), "Duplicate ACK completed message.");

        state.onSegmentAcknowledged(message, 2);
        check(!result.isDone(), "Missing fragment was ignored.");

        state.onSegmentAcknowledged(message, 1);

        check(result.isDone(), "All ACKs did not complete message.");
        check(result.join().messageId().equals("m1"), "Wrong receipt.");
        check(state.pendingMessageCount() == 0, "Pending state leaked.");
        check(state.pendingBytes() == 0, "Pending bytes leaked.");
        check(scheduler.size() == 0, "Queued segments leaked.");

        System.out.println("PASS: admission and ACK completion");

        CompletableFuture<SendReceipt> timedOut =
            new CompletableFuture<>();

        state.admitSend(
            streamId, "m2", payload,
            start, timeout, start,
            timedOut
        );

        state.expireMessages(start + timeout);

        check(
            timedOut.isCompletedExceptionally(),
            "Expired message did not fail."
        );

        check(state.getStream(streamId) == null, "Timed-out stream remains.");
        check(state.pendingMessageCount() == 0, "Timeout leaked pending state.");
        check(state.pendingBytes() == 0, "Timeout leaked bytes.");
        check(scheduler.size() == 0, "Timeout leaked queued segments.");

        System.out.println("PASS: deadline closes stream and cleans state");

        int anotherStream = state.openNewStream(StreamPurpose.FILE);
        CompletableFuture<SendReceipt> interrupted =
            new CompletableFuture<>();

        state.admitSend(
            anotherStream, "m3", payload,
            start, timeout, start,
            interrupted
        );

        state.closeAll(new ProtocolException(
            ErrorCode.CANCELLED,
            "Test shutdown.",
            false
        ));

        check(
            interrupted.isCompletedExceptionally(),
            "Shutdown left a future pending."
        );

        check(state.pendingMessageCount() == 0, "Shutdown leaked state.");
        check(state.pendingBytes() == 0, "Shutdown leaked bytes.");
        check(scheduler.size() == 0, "Shutdown leaked queue.");

        System.out.println("PASS: shutdown cleanup");
        System.out.println("ALL CHECKS PASSED");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}