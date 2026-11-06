package org.streamcollab.shared.protocol;

public record DataFrame(
    PacketHeader header,
    byte[] payload
) {
    public DataFrame {
        if (header == null) {
            throw new IllegalArgumentException("PacketHeader cannot be null.");
        }

        if (payload == null) {
            throw new IllegalArgumentException("Payload cannot be null.");
        }

        if (payload.length > PacketHeader.MAX_PAYLOAD_LENGTH) {
            throw new IllegalArgumentException("Payload length exceeds the limit.");
        }

    }
}
