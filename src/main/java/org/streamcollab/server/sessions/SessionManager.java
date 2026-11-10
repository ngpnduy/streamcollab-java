package org.streamcollab.server.sessions;

import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Registry of authenticated sessions and owner of their lifecycle.
 *
 * <h2>Concurrency</h2>
 * <ul>
 *   <li>Reads ({@link #get}, {@link #activeSessions}) are lock-free over concurrent maps.</li>
 *   <li>Every state transition (create, bind, expire) happens under {@code registryLock}, so the
 *       {@code user -> session} index and the session state can never disagree.</li>
 *   <li>Listeners are invoked <em>after</em> the lock is released. This prevents lock-order
 *       deadlocks when a listener (presence, routing) sends messages or reads sessions.</li>
 * </ul>
 *
 * <p>Policy: one active session per user. A new login replaces the old session
 * ({@link EndReason#REPLACED}); this makes reconnect after a crash work before the old session
 * would have timed out.
 */
public final class SessionManager {
    private static final System.Logger LOG = System.getLogger(SessionManager.class.getName());
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    public record Limits(int maxSessions, long sessionTimeoutMs, long bindTimeoutMs) {
        public Limits {
            if (maxSessions < 1 || sessionTimeoutMs < 100 || bindTimeoutMs < 100) {
                throw new IllegalArgumentException("invalid session limits");
            }
        }
    }

    private final ServerClock clock;
    private final SecureRandom random;
    private final Limits limits;
    private final ReentrantLock registryLock = new ReentrantLock();
    private long nextWireSessionId = 1;
    private final Map<String, Session> bySessionId = new ConcurrentHashMap<>();
    private final Map<String, Session> byUserId = new ConcurrentHashMap<>();
    private final List<SessionListener> listeners = new CopyOnWriteArrayList<>();

    public SessionManager(ServerClock clock, SecureRandom random, Limits limits) {
        this.clock = clock;
        this.random = random;
        this.limits = limits;
    }

    public Limits limits() {
        return limits;
    }

    public void addListener(SessionListener listener) {
        listeners.add(listener);
    }

    private int allocateWireSessionIdLocked() {
        if (nextWireSessionId > Integer.MAX_VALUE) {
            throw new ServerException(ErrorCode.BACKPRESSURE, "UDP session ID space exhausted.", false);
        }
        return (int) nextWireSessionId++;
    }

    /**
     * Creates a new session after successful authentication. Replaces any existing session of
     * the same user.
     *
     * @throws ServerException BACKPRESSURE when the server is at its session limit
     */
    public Session create(String userId, String displayName, InetSocketAddress controlAddress) {
        Session replaced = null;
        Session created;
        registryLock.lock();
        try {
            Session existing = byUserId.get(userId);
            int liveCount = bySessionId.size() - (existing != null ? 1 : 0);
            if (liveCount >= limits.maxSessions()) {
                throw new ServerException(ErrorCode.BACKPRESSURE, "Server is at its session limit.", true);
            }
            int wireSessionId = allocateWireSessionIdLocked();
            created = new Session(newSessionId(), wireSessionId, userId, displayName, controlAddress,
                    randomBytes(32), clock.now(), clock.nanoTime());
            if (existing != null) {
                endLocked(existing);
                replaced = existing;
            }
            bySessionId.put(created.sessionId(), created);
            byUserId.put(userId, created);
        } finally {
            registryLock.unlock();
        }
        if (replaced != null) {
            LOG.log(System.Logger.Level.INFO, "session {0} replaced by new login", replaced);
            fireEnded(replaced, EndReason.REPLACED);
        }
        LOG.log(System.Logger.Level.INFO, "session created {0} from {1}", created, controlAddress);
        return created;
    }

    public Optional<Session> get(String sessionId) {
        return sessionId == null ? Optional.empty() : Optional.ofNullable(bySessionId.get(sessionId));
    }

    /** The user's ACTIVE session, if any. Sessions still awaiting UDP binding are not online. */
    public Optional<Session> activeSessionForUser(String userId) {
        Session s = userId == null ? null : byUserId.get(userId);
        return s != null && s.isActive() ? Optional.of(s) : Optional.empty();
    }

    /** Snapshot of ACTIVE sessions sorted by user ID. */
    public List<Session> activeSessions() {
        List<Session> list = new ArrayList<>();
        for (Session s : bySessionId.values()) {
            if (s.isActive()) {
                list.add(s);
            }
        }
        list.sort(Comparator.comparing(Session::userId));
        return list;
    }

    public int liveSessionCount() {
        return bySessionId.size();
    }

    /**
     * Binds (or re-binds) the UDP endpoint of a session after verifying the HMAC proof.
     * The transport adapter calls this only for packets that already passed AEAD authentication
     * with the session's keys; the proof is an additional, transport-independent check.
     */
    public BindResult bindUdpEndpoint(String sessionId, InetSocketAddress endpoint, String nonce, String proof) {
        if (endpoint == null) {
            return BindResult.failure(ErrorCode.INVALID_REQUEST, "missing endpoint");
        }
        boolean first;
        Session session;
        registryLock.lock();
        try {
            session = bySessionId.get(sessionId);
            if (session == null || session.state() == SessionState.ENDED) {
                return BindResult.failure(ErrorCode.SESSION_EXPIRED, "unknown or expired session");
            }
            if (!BindingProof.verify(session.bindKeyInternal(), sessionId, nonce, proof)) {
                LOG.log(System.Logger.Level.WARNING, "rejected UDP bind with invalid proof for {0} from {1}",
                        session, endpoint);
                return BindResult.failure(ErrorCode.AUTH_FAILED, "invalid binding proof");
            }
            if (!session.consumeNonce(nonce)) {
                return BindResult.failure(ErrorCode.PROTOCOL_ERROR, "binding nonce reused or bind limit reached");
            }
            first = session.state() == SessionState.AWAITING_BIND;
            InetSocketAddress previous = session.udpEndpoint();
            session.setUdpEndpoint(endpoint);
            session.setLastSeenNanos(clock.nanoTime());
            session.setState(SessionState.ACTIVE);
            if (!first && !endpoint.equals(previous)) {
                LOG.log(System.Logger.Level.INFO, "session {0} re-bound from {1} to {2}", session, previous, endpoint);
            }
        } finally {
            registryLock.unlock();
        }
        if (first) {
            LOG.log(System.Logger.Level.INFO, "session active {0}", session);
            for (SessionListener l : listeners) {
                try {
                    l.onSessionActivated(session);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "session listener failed", e);
                }
            }
        }
        return BindResult.success(session, first);
    }

    /** Records liveness. Called for every authenticated message from the bound endpoint. */
    public void touch(Session session) {
        if (session.state() != SessionState.ENDED) {
            session.setLastSeenNanos(clock.nanoTime());
        }
    }

    /** Ends a session. Idempotent: returns false if it had already ended. */
    public boolean expire(String sessionId, EndReason reason) {
        Session session;
        registryLock.lock();
        try {
            session = bySessionId.get(sessionId);
            if (session == null || session.state() == SessionState.ENDED) {
                return false;
            }
            endLocked(session);
        } finally {
            registryLock.unlock();
        }
        LOG.log(System.Logger.Level.INFO, "session ended {0}: {1}", session, reason);
        fireEnded(session, reason);
        return true;
    }

    /** Expires sessions whose bind or heartbeat deadline passed. Called periodically. */
    public int sweep() {
        long now = clock.nanoTime();
        long bindTimeout = TimeUnit.MILLISECONDS.toNanos(limits.bindTimeoutMs());
        long sessionTimeout = TimeUnit.MILLISECONDS.toNanos(limits.sessionTimeoutMs());
        int expired = 0;
        for (Session s : List.copyOf(bySessionId.values())) {
            if (s.state() == SessionState.AWAITING_BIND && now - s.createdNanos() > bindTimeout) {
                expired += expire(s.sessionId(), EndReason.BIND_TIMEOUT) ? 1 : 0;
            } else if (s.state() == SessionState.ACTIVE && now - s.lastSeenNanos() > sessionTimeout) {
                expired += expire(s.sessionId(), EndReason.HEARTBEAT_TIMEOUT) ? 1 : 0;
            }
        }
        return expired;
    }

    /** Ends every session; used on server shutdown. */
    public void shutdown() {
        for (Session s : List.copyOf(bySessionId.values())) {
            expire(s.sessionId(), EndReason.SERVER_SHUTDOWN);
        }
    }

    private void endLocked(Session session) {
        session.setState(SessionState.ENDED);
        bySessionId.remove(session.sessionId());
        byUserId.remove(session.userId(), session);
    }

    private void fireEnded(Session session, EndReason reason) {
        try {
            for (SessionListener l : listeners) {
                try {
                    l.onSessionEnded(session, reason);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "session listener failed", e);
                }
            }
        } finally {
            session.wipeSecrets();
        }
    }

    private String newSessionId() {
        return "s_" + B64.encodeToString(randomBytes(18));
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }
}
