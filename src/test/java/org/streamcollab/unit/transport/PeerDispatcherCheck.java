package org.streamcollab.unit.transport;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.internal.PeerDispatcher;
import org.streamcollab.shared.transport.internal.PeerState;

public final class PeerDispatcherCheck {
    public static void main(String[] args) {
        testFullQueueAndEarlyAck();
        testWriteFailure();
        testWindowOrderingAndRetry();

        System.out.println("ALL CHECKS PASSED");
    }

    private static void testWindowOrderingAndRetry() {
        var state = new PeerState("receiver");
        int stream = state.openNewStream(StreamPurpose.CHAT);
        var result = new CompletableFuture<SendReceipt>();
        state.admitSend(stream, "window", new byte[ProtocolLimits.MAX_SEGMENT_DATA_BYTES + 1],
            0, 100_000, 0, result);
        var dispatcher = createDispatcher(state);
        var queue = new ArrayBlockingQueue<PeerDispatcher.WriteAttempt>(1);
        int budget = ProtocolLimits.MAX_UDP_PAYLOAD_BYTES;
        check(dispatcher.tryDispatch(queue::offer, budget), "Missing bootstrap grant");
        var original = queue.remove();
        dispatcher.onWriteSucceeded(original.packetNumber(), 1);
        dispatcher.onAuthenticatedAck(12, new AckFrame(List.of(), 0));
        dispatcher.onAuthenticatedAck(11, new AckFrame(List.of(), 5));
        check(!dispatcher.tryDispatch(queue::offer, budget), "Stale grant reopened the window");

        // Fragment 1 is queued ahead of the retry, but has no reservation.
        state.onTimer(101, 100, 2);
        check(dispatcher.tryDispatch(queue::offer, budget), "Lost fragment stalled at zero credit");
        var retry = queue.remove();
        check(retry.fragmentIndex() == original.fragmentIndex(), "New fragment consumed retry credit");
        dispatcher.onWriteSucceeded(retry.packetNumber(), 102);
        dispatcher.onAuthenticatedAck(10, new AckFrame(List.of(
            new AckFrame.AckRange(original.packetNumber(), original.packetNumber())), 5));
        check(original.message().isAcknowledged(0), "Older ACK ranges were ignored");
        check(!dispatcher.tryDispatch(queue::offer, budget), "Older ACK overwrote zero credit");
        dispatcher.onAuthenticatedAck(13, new AckFrame(List.of(), 1));
        check(dispatcher.tryDispatch(queue::offer, budget), "New grant did not reopen the window");
        check(queue.remove().fragmentIndex() == 1, "Wrong fragment after window reopened");
        System.out.println("PASS: stale credit, late ACK ranges and reserved retry at zero window");
    }

    private static PeerDispatcher createDispatcher(PeerState state) {
        /*
         * Test-only sealer.
         * The bytes are deliberately not a valid encrypted packet.
         */
        return new PeerDispatcher(
            state,
            123,
            (header, plaintext) -> new byte[
                PacketHeader.HEADER_SIZE
                    + plaintext.length
                    + ProtocolLimits.AUTH_TAG_SIZE
            ]
        );
    }

    private static void testFullQueueAndEarlyAck() {
        PeerState state = new PeerState("receiver");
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

        PeerDispatcher dispatcher = createDispatcher(state);

        int originalQueueSize = state.getSendScheduler().size();

        // Simulate an I/O queue that cannot accept another datagram.
        boolean accepted = dispatcher.tryDispatch(
            attempt -> false,
            ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
        );

        check(!accepted, "Full I/O queue accepted an attempt.");
        check(!dispatcher.hasWriteInProgress(), "Rejected attempt leaked.");

        check(
            state.getSendScheduler().size() == originalQueueSize,
            "Rejected dispatch removed the segment."
        );

        check(!result.isDone(), "Rejected dispatch completed the send.");

        var ioQueue =
            new ArrayBlockingQueue<PeerDispatcher.WriteAttempt>(1);

        accepted = dispatcher.tryDispatch(
            ioQueue::offer,
            ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
        );

        check(accepted, "Dispatch was not accepted.");
        check(dispatcher.hasWriteInProgress(), "Missing write reservation.");

        check(
            state.getSendScheduler().size() == 0,
            "Accepted dispatch did not remove the queue entry."
        );

        // Only one write may await its I/O result for this peer.
        check(
            !dispatcher.tryDispatch(
                ioQueue::offer,
                ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
            ),
            "A second write was dispatched before the first result."
        );

        var attempt = ioQueue.remove();

        // The rejected attempt consumed packet number 0.
        check(
            attempt.packetNumber() == 1,
            "A previously allocated packet number was reused."
        );

        // Simulate an authenticated ACK arriving before send completion.
        dispatcher.onAuthenticatedAck(
            new AckFrame(
                List.of(new AckFrame.AckRange(
                    attempt.packetNumber(),
                    attempt.packetNumber()
                )),
                0
            )
        );

        check(
            !result.isDone(),
            "Early ACK completed the send before its I/O result."
        );

        check(
            state.getLossDetector().trackedPacketCount() == 0,
            "Packet was tracked before send completion."
        );

        // Simulate the send worker reporting success.
        dispatcher.onWriteSucceeded(
            attempt.packetNumber(),
            100
        );

        check(result.isDone(), "Deferred ACK was not applied.");
        check(result.join().messageId().equals("m1"), "Wrong receipt.");

        check(
            !dispatcher.hasWriteInProgress(),
            "Write reservation leaked."
        );

        check(
            state.pendingMessageCount() == 0,
            "Pending message leaked."
        );

        check(
            state.getLossDetector().trackedPacketCount() == 0,
            "Packet tracking leaked after ACK."
        );

        System.out.println("PASS: full I/O queue preserves the segment");
        System.out.println("PASS: packet numbers are not reused");
        System.out.println("PASS: early ACK is applied after send completion");
    }

    private static void testWriteFailure() {
        PeerState state = new PeerState("receiver");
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

        PeerDispatcher dispatcher = createDispatcher(state);

        var ioQueue =
            new ArrayBlockingQueue<PeerDispatcher.WriteAttempt>(1);

        check(
            dispatcher.tryDispatch(
                ioQueue::offer,
                ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
            ),
            "Dispatch was not accepted."
        );

        var attempt = ioQueue.remove();

        dispatcher.onWriteFailed(
            attempt.packetNumber(),
            new IOException("Simulated UDP send failure.")
        );

        check(
            result.isCompletedExceptionally(),
            "I/O failure did not fail the send."
        );

        check(state.getStream(streamId) == null, "Failed stream remains.");
        check(state.pendingMessageCount() == 0, "Pending state leaked.");
        check(!dispatcher.hasWriteInProgress(), "Write state leaked.");

        System.out.println("PASS: I/O failure closes the stream");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}