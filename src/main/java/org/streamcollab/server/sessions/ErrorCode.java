package org.streamcollab.server.sessions;

/**
 * Error codes shared by the server modules. Names match the team contract in
 * {@code task_assignment.md} section 5.1 so they can be sent on the wire unchanged.
 */
public enum ErrorCode {
    INVALID_REQUEST(false),
    AUTH_FAILED(false),
    SESSION_EXPIRED(false),
    PEER_OFFLINE(true),
    TIMEOUT(true),
    BACKPRESSURE(true),
    PROTOCOL_ERROR(false),
    FILE_REJECTED(false),
    HASH_MISMATCH(false),
    CANCELLED(false),
    IO_ERROR(true);

    private final boolean retryableByDefault;

    ErrorCode(boolean retryableByDefault) {
        this.retryableByDefault = retryableByDefault;
    }

    public boolean retryableByDefault() {
        return retryableByDefault;
    }
}
