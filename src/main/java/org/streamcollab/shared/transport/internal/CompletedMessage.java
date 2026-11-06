package org.streamcollab.shared.transport.internal;

import java.util.Objects;

public record CompletedMessage(
    String messageId,
    byte[] payload
) {
    public CompletedMessage {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(payload, "payload");
        payload = payload.clone();
    }

    @Override 
    public byte[] payload() {
        return payload.clone();
    }
}
