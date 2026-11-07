package org.streamcollab.shared.transport.internal;

import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.transport.ReliableTransport.DeliveryStatus;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;

public final class PendingMessage {
    private final int streamId;
    private final String messageId;
    private final List<MessageSegment> segments;

    private final long startedAtNanos;
    private final long timeoutNanos;

    private final BitSet acknowledged;
    private int acknowledgedCount;
    private final BitSet outstanding = new BitSet();

    void reserveFragment(int index) { outstanding.set(index); }
    boolean isReserved(int index) { return outstanding.get(index); }
    int outstandingCount() { return outstanding.cardinality(); }
    private boolean terminal;

    private final CompletableFuture<SendReceipt> result;

    public PendingMessage(
        int streamId,
        List<MessageSegment> segments,
        long startedAtNanos,
        long timeoutNanos,
        CompletableFuture<SendReceipt> result
    ) {
        Objects.requireNonNull(segments, "segments");
        Objects.requireNonNull(result, "result");

        if (segments.isEmpty()) {
            throw new IllegalArgumentException(
                "Pending message must contain at least one segment."
            );
        }

        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException(
                "Timeout must be positive."
            );
        }

        List<MessageSegment> copy = List.copyOf(segments);
        MessageSegment first = copy.get(0);

        if (copy.size() != first.fragmentCount()) {
            throw new IllegalArgumentException(
                "Incomplete segment list."
            );
        }

        for (int i = 0; i < copy.size(); i++) {
            MessageSegment segment = copy.get(i);

            if (!segment.messageId().equals(first.messageId())
                    || segment.firstSequence() != first.firstSequence()
                    || segment.fragmentIndex() != i
                    || segment.fragmentCount() != copy.size()
                    || segment.totalMessageBytes()
                        != first.totalMessageBytes()) {
                throw new IllegalArgumentException(
                    "Inconsistent segment list."
                );
            }
        }

        this.streamId = streamId;
        this.messageId = first.messageId();
        this.segments = copy;
        this.startedAtNanos = startedAtNanos;
        this.timeoutNanos = timeoutNanos;
        this.result = result;
        this.acknowledged = new BitSet(copy.size());
    }

    public int streamId() {
        return streamId;
    }

    public String messageId() {
        return messageId;
    }

    public List<MessageSegment> segments() {
        return segments;
    }

    public CompletionStage<SendReceipt> completion() {
        return result.minimalCompletionStage();
    }

    // return true only when fragment is ACKed the first time
    public boolean acknowledge(int fragmentIndex) {
        checkIndex(fragmentIndex);

        if (terminal || acknowledged.get(fragmentIndex)) {
            return false;
        }

        outstanding.clear(fragmentIndex);
        acknowledged.set(fragmentIndex);
        acknowledgedCount++;
        return true;
    }

    public boolean isAcknowledged(int fragmentIndex) {
        checkIndex(fragmentIndex);
        return acknowledged.get(fragmentIndex);
    }

    public boolean allAcknowledged() {
        return acknowledgedCount == segments.size();
    }

    public boolean isExpired(long nowNanos) {
        return !terminal
            && nowNanos - startedAtNanos >= timeoutNanos;
    }

    public boolean isTerminal() {
        return terminal;
    }

    public void succeed() {
        if (terminal) {
            return;
        }

        if (!allAcknowledged()) {
            throw new IllegalStateException(
                "Cannot complete before all fragments are acknowledged."
            );
        }

        terminal = true;

        result.complete(new SendReceipt(
            messageId,
            DeliveryStatus.PEER_RECEIVED
        ));
    }

    public void fail(Throwable cause) {
        Objects.requireNonNull(cause, "cause");

        if (terminal) {
            return;
        }

        terminal = true;
        result.completeExceptionally(cause);
    }

    private void checkIndex(int index) {
        if (index < 0 || index >= segments.size()) {
            throw new IllegalArgumentException(
                "Invalid fragment index."
            );
        }
    }
}
