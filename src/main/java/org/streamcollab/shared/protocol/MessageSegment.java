package org.streamcollab.shared.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public record MessageSegment(
    String messageId,
    long firstSequence,
    int fragmentIndex,
    int fragmentCount,
    int totalMessageBytes,
    byte[] data
) {
    public MessageSegment {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(data, "data");

        if (messageId.isBlank()
            || messageId.length() > ProtocolLimits.MAX_MESSAGE_ID_BYTES
            || messageId.getBytes(StandardCharsets.UTF_8).length > ProtocolLimits.MAX_MESSAGE_ID_BYTES) {
            throw new IllegalArgumentException("Invalid messageId.");
        }

        if (totalMessageBytes < 0
            || totalMessageBytes > ProtocolLimits.MAX_APP_MESSAGE_BYTES
        ) {
            throw new IllegalArgumentException("Invalid message size.");
        }

        int chunkSize = ProtocolLimits.MAX_SEGMENT_DATA_BYTES;

        int expectedCount = Math.max(
            1,
            (totalMessageBytes + chunkSize - 1) / chunkSize
        );

        if (fragmentCount != expectedCount) {
            throw new IllegalArgumentException("Fragment count does not match message size.");
        }

        if (fragmentIndex < 0 || fragmentIndex >= fragmentCount) {
            throw new IllegalArgumentException("Invalid fragment index.");
        }

        if (firstSequence < 0
            || firstSequence > Long.MAX_VALUE - fragmentCount
        ) {
            throw new IllegalArgumentException("Sequence exhausted.");
        }

        int offset = fragmentIndex * chunkSize;
        int expectedLength = Math.min(
            chunkSize,
            totalMessageBytes - offset
        );

        if (data.length != expectedLength) {
            throw new IllegalArgumentException("Fragment length does not match metadata.");
        }

        data = data.clone();
    }

    public long streamSequence() {
        return firstSequence + fragmentIndex;
    }

    public long endSequenceExclusive() {
        return firstSequence + fragmentCount;
    }

    @Override 
    public byte[] data() {
        return data.clone();
    }
}
