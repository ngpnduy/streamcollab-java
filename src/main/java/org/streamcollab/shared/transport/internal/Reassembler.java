package org.streamcollab.shared.transport.internal;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.protocol.ProtocolLimits;

public final class Reassembler {
    public enum AdmissionResult {
        ACCEPTED,
        DUPLICATE,
        NO_CREDIT
    }

    private final TreeMap<Long, Assembly> messages = new TreeMap<>();
    private long nextExpectedSequence = 0;

    public AdmissionResult accept(MessageSegment segment) {
        long first = segment.firstSequence();
        long end = segment.endSequenceExclusive();

        if (end <= nextExpectedSequence) {
            return AdmissionResult.DUPLICATE;
        }

        if (first < nextExpectedSequence) {
            throw new IllegalArgumentException("Message overlaps delivered sequence range.");
        }

        Assembly assembly = messages.get(first);

        if (assembly != null) {
            return assembly.add(segment);
        }

        var previous = messages.lowerEntry(first);
        if (previous != null && previous.getValue().endSequence > first) {
            throw new IllegalArgumentException("Message overlaps a previous assembly.");
        }

        Map.Entry<Long, Assembly> next = messages.ceilingEntry(first);

        if (next != null && end > next.getKey()) {
            throw new IllegalArgumentException(
                "Message sequence ranges overlap."
            );
        }

        // Keep an open slot for the missing message at the beginning of the stream
        int limit = ProtocolLimits.MAX_REASSEMBLY_MESSAGES;

        boolean headMissing = !messages.containsKey(nextExpectedSequence);

        if (headMissing && first != nextExpectedSequence) {
            limit--;
        }

        if (messages.size() >= limit) {
            return AdmissionResult.NO_CREDIT;
        }

        Assembly created = new Assembly(segment);
        AdmissionResult result = created.add(segment);
        messages.put(first, created);

        return result;
    }

    boolean hasCompletedInOrder() {
        var head = messages.get(nextExpectedSequence);
        return head != null && head.isComplete();
    }

    public Optional<CompletedMessage> pollCompletedInOrder() {
        Assembly head = messages.get(nextExpectedSequence);

        if (head == null || !head.isComplete()) {
            return Optional.empty();
        }

        CompletedMessage completed = head.build();

        messages.remove(nextExpectedSequence);
        nextExpectedSequence = head.endSequence;

        return Optional.of(completed);
    }

    int freeFragmentSlots() {
        int maxFragments = Math.ceilDiv(ProtocolLimits.MAX_APP_MESSAGE_BYTES,
            ProtocolLimits.MAX_SEGMENT_DATA_BYTES);
        int free = (ProtocolLimits.MAX_REASSEMBLY_MESSAGES - messages.size()) * maxFragments;
        for (Assembly assembly : messages.values()) {
            free += assembly.fragments.length - assembly.receivedCount;
        }
        return free;
    }

    public void clear() {
        messages.clear();
        // used when closing a stream; no reuse closed stream
    }

    private static final class Assembly {
        private final String messageId;
        private final long firstSequence;
        private final long endSequence;
        private final int totalBytes;
        private final byte[][] fragments;

        private int receivedCount;

        Assembly(MessageSegment segment) {
            this.messageId = segment.messageId();
            this.firstSequence = segment.firstSequence();
            this.endSequence = segment.endSequenceExclusive();
            this.totalBytes = segment.totalMessageBytes();
            this.fragments = new byte[segment.fragmentCount()][];
        }

        AdmissionResult add(MessageSegment segment) {
            if (!messageId.equals(segment.messageId())
                || firstSequence != segment.firstSequence()
                || fragments.length != segment.fragmentCount()
                || totalBytes != segment.totalMessageBytes()) {
                throw new IllegalArgumentException("Conflicting message metadata.");
            }

            int index = segment.fragmentIndex();
            byte[] incoming = segment.data();
            byte[] existing = fragments[index];

            if (existing != null) {
                if (!Arrays.equals(existing, incoming)) {
                    throw new IllegalArgumentException("Duplicate fragment has different content.");
                }

                return AdmissionResult.DUPLICATE;
            }

            fragments[index] = incoming;
            receivedCount++;

            return AdmissionResult.ACCEPTED;
        }

        boolean isComplete() {
            return receivedCount == fragments.length;
        }

        CompletedMessage build() {
            byte[] payload = new byte[totalBytes];
            int offset = 0;

            for (byte[] fragment : fragments) {
                System.arraycopy(fragment, 0, payload, offset, fragment.length);

                offset += fragment.length;
            }

            return new CompletedMessage(messageId, payload);
        }

    }

}
