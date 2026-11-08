package org.streamcollab.server.sessions;

/** Server-side session lifecycle. See docs/server.md "Server session" state diagram. */
public enum SessionState {
    /** TLS login succeeded; waiting for an authenticated UDP_BIND. Not visible in presence. */
    AWAITING_BIND,
    /** UDP endpoint bound; may send/receive application traffic. */
    ACTIVE,
    /** Terminal. Resources released; the session ID is never reused. */
    ENDED
}
