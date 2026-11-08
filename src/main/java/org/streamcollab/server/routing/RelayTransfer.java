package org.streamcollab.server.routing;

import java.util.concurrent.Semaphore;

/**
 * Server-side record of one relayed transfer. The server never stores file content: it keeps
 * only the authorized sender/recipient pair, offered metadata, the relay window and state.
 *
 * <p>State transitions are serialized by {@code synchronized} methods on this object.
 * Terminal states are final; a COMPLETED transfer is never retroactively cancelled.
 */
public final class RelayTransfer {

    public enum State {
        OFFERED, ACCEPTED, TRANSFERRING, FINISHED, COMPLETED, REJECTED, CANCELLED, FAILED;

        public boolean terminal() {
            return this == COMPLETED || this == REJECTED || this == CANCELLED || this == FAILED;
        }
    }

    final String transferId;
    final String senderSessionId;
    final String senderUserId;
    final String recipientSessionId;
    final String recipientUserId;
    final String filename;
    final long sizeBytes;
    final int chunkSize;
    final String sha256;
    final long createdNanos;
    /** Chunks forwarded to the recipient's transport but not yet acknowledged by it. */
    final Semaphore window;
    private final int windowSize;

    private State state = State.OFFERED;
    private long lastActivityNanos;
    private long endedNanos;
    private long relayedBytes;
    private boolean windowOpenedForShutdown;

    RelayTransfer(String transferId, String senderSessionId, String senderUserId, String recipientSessionId,
                  String recipientUserId, String filename, long sizeBytes, int chunkSize, String sha256,
                  int windowSize, long nowNanos) {
        this.transferId = transferId;
        this.senderSessionId = senderSessionId;
        this.senderUserId = senderUserId;
        this.recipientSessionId = recipientSessionId;
        this.recipientUserId = recipientUserId;
        this.filename = filename;
        this.sizeBytes = sizeBytes;
        this.chunkSize = chunkSize;
        this.sha256 = sha256;
        this.windowSize = windowSize;
        this.window = new Semaphore(windowSize);
        this.createdNanos = nowNanos;
        this.lastActivityNanos = nowNanos;
    }

    public String transferId() {
        return transferId;
    }

    public synchronized State state() {
        return state;
    }

    public synchronized long relayedBytes() {
        return relayedBytes;
    }

    synchronized long lastActivityNanos() {
        return lastActivityNanos;
    }

    synchronized long endedNanos() {
        return endedNanos;
    }

    /** Chunks currently held in the relay window (for tests/metrics). */
    public int inFlightChunks() {
        synchronized (this) {
            if (windowOpenedForShutdown) {
                return 0;
            }
        }
        return Math.max(0, windowSize - window.availablePermits());
    }

    synchronized boolean involves(String sessionId) {
        return senderSessionId.equals(sessionId) || recipientSessionId.equals(sessionId);
    }

    /** Moves to {@code next} if the current state is one of {@code from}. */
    synchronized boolean transition(State next, long nowNanos, State... from) {
        if (state.terminal()) {
            return false;
        }
        for (State f : from) {
            if (state == f) {
                state = next;
                lastActivityNanos = nowNanos;
                if (next.terminal()) {
                    endedNanos = nowNanos;
                    openWindowForShutdown();
                }
                return true;
            }
        }
        return false;
    }

    /** Ends the transfer from any non-terminal state. */
    synchronized boolean terminate(State terminalState, long nowNanos) {
        if (state.terminal()) {
            return false;
        }
        state = terminalState;
        lastActivityNanos = nowNanos;
        endedNanos = nowNanos;
        openWindowForShutdown();
        return true;
    }

    synchronized void recordChunk(int length, long nowNanos) {
        relayedBytes += length;
        lastActivityNanos = nowNanos;
    }

    /** Wakes any sender lane waiting for window space so it can observe the terminal state. */
    private void openWindowForShutdown() {
        if (!windowOpenedForShutdown) {
            windowOpenedForShutdown = true;
            window.release(windowSize * 2 + 1);
        }
    }
}
