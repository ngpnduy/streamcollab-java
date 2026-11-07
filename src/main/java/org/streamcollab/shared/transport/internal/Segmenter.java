package org.streamcollab.shared.transport.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.protocol.ProtocolLimits;

public final class Segmenter {
    private Segmenter() {}

    public static List<MessageSegment> segment(
        String messageId,
        long firstSequence,
        byte[] payload
    ) {
        Objects.requireNonNull(payload, "payload");

        if (payload.length > ProtocolLimits.MAX_APP_MESSAGE_BYTES) {
            throw new IllegalArgumentException("Message is too large.");
        }

        int chunkSize = ProtocolLimits.MAX_SEGMENT_DATA_BYTES;
        int count = Math.max(
            1,
            (payload.length + chunkSize - 1) / chunkSize
        );

        List<MessageSegment> segments = new ArrayList<>(count);

        for (int index = 0; index < count; index++) {
            int start = index * chunkSize;
            int end = Math.min(start + chunkSize, payload.length);

            segments.add(new MessageSegment(
                messageId,
                firstSequence,
                index,
                count,
                payload.length,
                Arrays.copyOfRange(payload, start, end)
            ));
        }

        return List.copyOf(segments);
    }
}
