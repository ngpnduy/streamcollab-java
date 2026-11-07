package org.streamcollab.server.sessions;

import java.util.Objects;

/** Typed application failure. Messages must never contain passwords or key material. */
public class ServerException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final ErrorCode code;
    private final boolean retryable;

    public ServerException(ErrorCode code, String message) {
        this(code, message, code.retryableByDefault());
    }

    public ServerException(ErrorCode code, String message, boolean retryable) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.retryable = retryable;
    }

    public ErrorCode code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }
}
