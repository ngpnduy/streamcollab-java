package org.streamcollab.server.routing;

import org.streamcollab.server.sessions.ErrorCode;

/**
 * Result of {@code route(sender_session_id, message)}. A rejection has already been reported to
 * the sender with the appropriate message (CHAT_RECEIPT FAILED, FILE_REJECT, FILE_CANCEL or ERROR);
 * the result is for logging, tests and transport-level accounting.
 */
public record RouteResult(boolean accepted, ErrorCode error, String detail) {
    private static final RouteResult OK = new RouteResult(true, null, "ok");

    public static RouteResult ok() {
        return OK;
    }

    /** Duplicate or late message handled idempotently (no state change). */
    public static RouteResult ignored(String detail) {
        return new RouteResult(true, null, detail);
    }

    public static RouteResult rejected(ErrorCode error, String detail) {
        return new RouteResult(false, error, detail);
    }
}
