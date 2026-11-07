package org.streamcollab.server.sessions;

import java.util.Optional;

/** Outcome of an authenticated UDP endpoint binding attempt. */
public record BindResult(boolean ok, Session session, boolean firstBind, ErrorCode error, String message) {

    public static BindResult success(Session session, boolean firstBind) {
        return new BindResult(true, session, firstBind, null, "bound");
    }

    public static BindResult failure(ErrorCode error, String message) {
        return new BindResult(false, null, false, error, message);
    }

    public Optional<Session> sessionIfOk() {
        return ok ? Optional.of(session) : Optional.empty();
    }
}
