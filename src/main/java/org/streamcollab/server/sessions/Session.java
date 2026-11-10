package org.streamcollab.server.sessions;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * One authenticated login. Identity fields are immutable; lifecycle fields are mutated only by
 * {@link SessionManager} (single writer under its lock) and read lock-free through volatiles.
 *
 * <p>The sender identity of every routed message is taken from this object, never from a
 * payload field.
 */
public final class Session {
    /** Maximum UDP_BIND attempts (nonces) remembered per session. */
    static final int MAX_BIND_NONCES = 64;

    private final String sessionId;
    private final int wireSessionId;
    private final String userId;
    private final String displayName;
    private final InetSocketAddress controlAddress;
    private final byte[] bindKey;
    private final Instant createdAt;
    private final long createdNanos;

    private volatile SessionState state = SessionState.AWAITING_BIND;
    private volatile InetSocketAddress udpEndpoint;
    private volatile long lastSeenNanos;
    private final Set<String> usedNonces = new LinkedHashSet<>();

    Session(String sessionId, int wireSessionId, String userId, String displayName, InetSocketAddress controlAddress,
            byte[] bindKey, Instant createdAt, long createdNanos) {
        this.sessionId = Objects.requireNonNull(sessionId);
        if (wireSessionId <= 0) {
            throw new IllegalArgumentException("wireSessionId must be positive");
        }
        this.wireSessionId = wireSessionId;
        this.userId = Objects.requireNonNull(userId);
        this.displayName = Objects.requireNonNull(displayName);
        this.controlAddress = controlAddress;
        this.bindKey = bindKey.clone();
        this.createdAt = createdAt;
        this.createdNanos = createdNanos;
        this.lastSeenNanos = createdNanos;
    }

    public String sessionId() {
        return sessionId;
    }

    public int wireSessionId() {
        return wireSessionId;
    }

    public String userId() {
        return userId;
    }

    public String displayName() {
        return displayName;
    }

    public InetSocketAddress controlAddress() {
        return controlAddress;
    }

    public Instant createdAt() {
        return createdAt;
    }

    long createdNanos() {
        return createdNanos;
    }

    public SessionState state() {
        return state;
    }

    public boolean isActive() {
        return state == SessionState.ACTIVE;
    }

    /** Bound UDP endpoint, or null before binding. */
    public InetSocketAddress udpEndpoint() {
        return udpEndpoint;
    }

    public long lastSeenNanos() {
        return lastSeenNanos;
    }

    /** Returns a copy of the bind key; only the control server needs it to send LOGIN_OK. */
    public byte[] bindKeyCopy() {
        return bindKey.clone();
    }

    byte[] bindKeyInternal() {
        return bindKey;
    }

    void setState(SessionState state) {
        this.state = state;
    }

    void setUdpEndpoint(InetSocketAddress endpoint) {
        this.udpEndpoint = endpoint;
    }

    void setLastSeenNanos(long nanos) {
        this.lastSeenNanos = nanos;
    }

    /** Records a nonce; false if reused or the per-session cap is reached. */
    synchronized boolean consumeNonce(String nonce) {
        if (usedNonces.size() >= MAX_BIND_NONCES || usedNonces.contains(nonce)) {
            return false;
        }
        usedNonces.add(nonce);
        return true;
    }

    void wipeSecrets() {
        Arrays.fill(bindKey, (byte) 0);
    }

    @Override
    public String toString() {
        // Never include bindKey.
        return "Session{" + userId + ", id=" + shortId() + ", state=" + state + ", udp=" + udpEndpoint + "}";
    }

    /** Shortened ID for logs. */
    public String shortId() {
        return sessionId.length() <= 8 ? sessionId : sessionId.substring(0, 8);
    }
}
