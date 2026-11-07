package org.streamcollab.server.sessions;

/**
 * Session lifecycle callbacks. Invoked by {@link SessionManager} after its registry lock is
 * released, so listeners may call back into the manager or send messages without deadlock.
 * Listeners must not block for long; exceptions are caught and logged.
 */
public interface SessionListener {
    default void onSessionActivated(Session session) {
    }

    default void onSessionEnded(Session session, EndReason reason) {
    }
}
