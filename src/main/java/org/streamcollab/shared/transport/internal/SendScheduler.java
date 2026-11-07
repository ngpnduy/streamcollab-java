package org.streamcollab.shared.transport.internal;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.Objects;

import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;

public final class SendScheduler {
    public record ScheduledSegment(
        PendingMessage message,
        int fragmentIndex
    ) {
        public MessageSegment segment() {
            return message.segments().get(fragmentIndex);
        }
    }

    // 1 round of service: control, chat, control, chat, file
    private static final StreamPurpose[] SERVICE_ORDER = {
        StreamPurpose.CONTROL,
        StreamPurpose.CHAT,
        StreamPurpose.CONTROL,
        StreamPurpose.CHAT,
        StreamPurpose.FILE
    };

    private final EnumMap<
        StreamPurpose,
        ArrayDeque<ScheduledSegment>
    > queues = new EnumMap<>(StreamPurpose.class);

    private final int capacity;
    private int size;
    private int cursor;

    public SendScheduler(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Invalid capacity.");
        }

        this.capacity = capacity;

        for (StreamPurpose purpose: StreamPurpose.values()) {
            queues.put(purpose, new ArrayDeque<>());
        }
    }

    public boolean canEnqueue(int segmentCount) {
        return segmentCount > 0
            && segmentCount <= capacity - size;
    }

    public void enqueueMessage(
        PendingMessage message,
        StreamPurpose purpose
    ) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(purpose, "purpose");

        int count = message.segments().size();

        if (!canEnqueue(count)) {
            throw new IllegalStateException("Scheduler is full.");
        }

        ArrayDeque<ScheduledSegment> queue = queues.get(purpose);

        for (int index = 0; index < count; index++) {
            queue.addLast(new ScheduledSegment(message, index));
        }

        size += count;
    }

    // peek next segment, no taking from queue
    // later used to check credit/budget/I/O capacity
    public ScheduledSegment peekNext() {
        return peekEligible(item -> true);
    }

    ScheduledSegment peekEligible(java.util.function.Predicate<ScheduledSegment> eligible) {
        for (int checked = 0; checked < SERVICE_ORDER.length; checked++) {
            ArrayDeque<ScheduledSegment> queue = queues.get(SERVICE_ORDER[cursor]);

            for (ScheduledSegment item : queue) {
                if (eligible.test(item)) return item;
            }

            advanceCursor();
        }

        return null;
    }

    // only call after successfully transferred to the dispatch channel
    // not called if I/O queue is full for budget is not enough
    public void removeHead(ScheduledSegment expected) {
        ArrayDeque<ScheduledSegment> queue = queues.get(SERVICE_ORDER[cursor]);

        if (!queue.removeFirstOccurrence(expected)) {
            throw new IllegalStateException("Scheduler head changed unexpectedly.");
        }

        size--;
        advanceCursor();
    }

    public boolean contains(
        PendingMessage message,
        int fragmentIndex
    ) {
        for (ArrayDeque<ScheduledSegment> queue: queues.values()) {
            for (ScheduledSegment item: queue) {
                if (item.message() == message
                    && item.fragmentIndex() == fragmentIndex) {
                        return true;
                }
            }
        }
        return false;
    }

    // return false when queue is full
    // Caller must keep retry request to retry later
    public boolean tryEnqueueRetry(
        PendingMessage message,
        int fragmentIndex,
        StreamPurpose purpose
    ) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(purpose, "purpose");

        if (fragmentIndex < 0
            || fragmentIndex >= message.segments().size()) {
            throw new IllegalArgumentException("Invalid fragment index.");
        }

        if (message.isTerminal()
            || message.isAcknowledged(fragmentIndex)) {
            return false;
        }

        if (contains(message, fragmentIndex)) {
            return true;
        }

        if (!canEnqueue(1)) {
            return false;
        }

        queues.get(purpose).addLast(
            new ScheduledSegment(message, fragmentIndex)
        );

        size++;
        return true;
    }

    public void removeSegment(
        PendingMessage message,
        int fragmentIndex
    ) {
        for (ArrayDeque<ScheduledSegment> queue: queues.values()) {
            int before = queue.size();

            queue.removeIf(item ->
                item.message() == message
                && item.fragmentIndex() == fragmentIndex
            );

            size -= before - queue.size();
        }
    }

    public void removeMessage(PendingMessage message) {
        for (ArrayDeque<ScheduledSegment> queue : queues.values()) {
            int before = queue.size();

            queue.removeIf(item -> item.message() == message);

            size -= before - queue.size();
        }
    }

    public int size() {
        return size;
    }

    public void clear() {
        queues.values().forEach(ArrayDeque::clear);
        size = 0;
    }

    private void advanceCursor() {
        cursor = (cursor + 1) % SERVICE_ORDER.length;
    }
}
