package org.streamcollab.server.sessions;

/** Why a session ended. Sent to the client in SESSION_ENDED when it may still be reachable. */
public enum EndReason {
    LOGOUT(true),
    REPLACED(true),
    BIND_TIMEOUT(false),
    HEARTBEAT_TIMEOUT(false),
    TRANSPORT_TIMEOUT(false),
    /** Outbound queue to this client overflowed: it cannot keep up with what it must receive. */
    SLOW_CONSUMER(true),
    SERVER_SHUTDOWN(true);

    private final boolean notifyClient;

    EndReason(boolean notifyClient) {
        this.notifyClient = notifyClient;
    }

    /** True when the client is plausibly still listening and should be told. */
    public boolean notifyClient() {
        return notifyClient;
    }
}
