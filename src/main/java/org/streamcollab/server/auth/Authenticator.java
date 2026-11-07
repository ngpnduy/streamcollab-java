package org.streamcollab.server.auth;

import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.ServerException;

/**
 * Verifies credentials against the {@link AccountStore}.
 *
 * <ul>
 *   <li>Unknown user, wrong password and disabled account all produce the same
 *       {@code AUTH_FAILED} message; unknown users still pay for one PBKDF2 run.</li>
 *   <li>Failed attempts are rate limited per username and per remote IP inside a sliding
 *       window. The tracking map is bounded.</li>
 *   <li>PBKDF2 is CPU-heavy, so at most {@code maxConcurrent} verifications run at once; extra
 *       logins wait briefly and then fail with {@code BACKPRESSURE}.</li>
 * </ul>
 * Thread-safe. Blocking: call from a per-connection virtual thread, or use
 * {@link #authenticateAsync}.
 */
public final class Authenticator {
    private static final System.Logger LOG = System.getLogger(Authenticator.class.getName());
    private static final int MAX_TRACKED_KEYS = 10_000;
    private static final String FAILED = "Invalid username or password.";

    public record Limits(int maxFailures, long failureWindowMs, int maxConcurrent) {
        public Limits {
            if (maxFailures < 1 || failureWindowMs < 1 || maxConcurrent < 1) {
                throw new IllegalArgumentException("invalid auth limits");
            }
        }
    }

    private final AccountStore accounts;
    private final PasswordHasher hasher;
    private final ServerClock clock;
    private final Limits limits;
    private final Semaphore cpuPermits;
    /** key -> failure timestamps (nanos). Access-ordered LRU bounded at MAX_TRACKED_KEYS. */
    private final Map<String, Deque<Long>> failures = new LinkedHashMap<>(256, 0.75f, true);

    public Authenticator(AccountStore accounts, PasswordHasher hasher, ServerClock clock, Limits limits) {
        this.accounts = accounts;
        this.hasher = hasher;
        this.clock = clock;
        this.limits = limits;
        this.cpuPermits = new Semaphore(limits.maxConcurrent(), true);
    }

    /** Asynchronous form of the contract {@code async authenticate(credentials) -> AuthResult}. */
    public CompletionStage<AuthResult> authenticateAsync(String username, char[] password, InetAddress remote,
                                                         Executor executor) {
        return CompletableFuture.supplyAsync(() -> authenticate(username, password, remote), executor);
    }

    /**
     * @throws ServerException AUTH_FAILED (wrong credentials or rate limited) or BACKPRESSURE
     */
    public AuthResult authenticate(String username, char[] password, InetAddress remote) {
        if (username == null || password == null || username.length() > 64 || password.length > 1024) {
            throw new ServerException(ErrorCode.INVALID_REQUEST, "Malformed credentials.");
        }
        String userKey = "u:" + username;
        String ipKey = remote == null ? null : "ip:" + remote.getHostAddress();
        if (isLimited(userKey) || (ipKey != null && isLimited(ipKey))) {
            LOG.log(System.Logger.Level.WARNING, "login rate limited for {0} from {1}", username, remote);
            throw new ServerException(ErrorCode.AUTH_FAILED, "Too many failed attempts; try again later.", true);
        }
        boolean ok;
        Optional<Account> account = accounts.find(username);
        acquireCpu();
        try {
            if (account.isEmpty()) {
                ok = hasher.verifyDummy(password);
            } else {
                ok = hasher.verify(password, account.get().passwordHash()) && !account.get().disabled();
            }
        } finally {
            cpuPermits.release();
        }
        if (!ok) {
            recordFailure(userKey);
            if (ipKey != null) {
                recordFailure(ipKey);
            }
            LOG.log(System.Logger.Level.INFO, "login failed for {0} from {1}", username, remote);
            throw new ServerException(ErrorCode.AUTH_FAILED, FAILED, false);
        }
        clearFailures(userKey);
        Account a = account.get();
        return new AuthResult(a.userId(), a.displayName());
    }

    private void acquireCpu() {
        try {
            if (!cpuPermits.tryAcquire(5, TimeUnit.SECONDS)) {
                throw new ServerException(ErrorCode.BACKPRESSURE, "Server busy; retry login.", true);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServerException(ErrorCode.BACKPRESSURE, "Interrupted.", true);
        }
    }

    private synchronized boolean isLimited(String key) {
        Deque<Long> q = failures.get(key);
        if (q == null) {
            return false;
        }
        prune(q);
        return q.size() >= limits.maxFailures();
    }

    private synchronized void recordFailure(String key) {
        Deque<Long> q = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        prune(q);
        q.addLast(clock.nanoTime());
        while (q.size() > limits.maxFailures()) {
            q.removeFirst();
        }
        if (failures.size() > MAX_TRACKED_KEYS) {
            Iterator<String> it = failures.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    private synchronized void clearFailures(String key) {
        failures.remove(key);
    }

    private void prune(Deque<Long> q) {
        long cutoff = clock.nanoTime() - TimeUnit.MILLISECONDS.toNanos(limits.failureWindowMs());
        while (!q.isEmpty() && q.peekFirst() - cutoff < 0) {
            q.removeFirst();
        }
    }
}
