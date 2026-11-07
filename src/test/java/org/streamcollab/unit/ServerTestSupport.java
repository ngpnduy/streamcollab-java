package org.streamcollab.unit;

import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.OutboundPort;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.BindResult;
import org.streamcollab.server.sessions.BindingProof;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionManager;

/** Shared fakes for server unit tests. */
public final class ServerTestSupport {
    private ServerTestSupport() {
    }

    /** Deterministic clock advanced by tests. */
    public static final class ManualClock implements ServerClock {
        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

        @Override
        public long nanoTime() {
            return nanos.get();
        }

        @Override
        public Instant now() {
            return Instant.ofEpochSecond(1_800_000_000L).plusNanos(nanos.get());
        }

        public void advanceMs(long ms) {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
        }
    }

    public record Sent(Session target, StreamKey stream, Messages.Outbound message, CompletableFuture<Void> ack) {
    }

    /**
     * Records every outbound message; completes sends immediately unless {@link #manualAck} is set or
     * the target user is in {@link #slowUsers} (their transport never ACKs until {@link #ackAll}).
     */
    public static final class RecordingPort implements OutboundPort {
        private final List<Sent> sent = new ArrayList<>();
        public volatile boolean manualAck;
        public final java.util.Set<String> slowUsers = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override
        public CompletionStage<Void> send(Session target, StreamKey stream, Messages.Outbound message) {
            CompletableFuture<Void> f = new CompletableFuture<>();
            synchronized (this) {
                sent.add(new Sent(target, stream, message, f));
            }
            if (!manualAck && !slowUsers.contains(target.userId())) {
                f.complete(null); // outside the lock: completion may trigger the next queued send
            }
            return f;
        }

        public synchronized List<Sent> all() {
            return List.copyOf(sent);
        }

        public synchronized void clear() {
            sent.clear();
        }

        /** Messages of a type sent to a user. */
        public synchronized <T extends Messages.Outbound> List<T> to(String userId, Class<T> type) {
            List<T> out = new ArrayList<>();
            for (Sent s : sent) {
                if (s.target().userId().equals(userId) && type.isInstance(s.message())) {
                    out.add(type.cast(s.message()));
                }
            }
            return out;
        }

        public synchronized List<Sent> sentTo(String userId) {
            List<Sent> out = new ArrayList<>();
            for (Sent s : sent) {
                if (s.target().userId().equals(userId)) {
                    out.add(s);
                }
            }
            return out;
        }

        /** Acknowledges all outstanding sends (repeats until queued follow-ups are drained too). */
        public void ackAll() {
            slowUsers.clear();
            boolean progress = true;
            while (progress) {
                progress = false;
                for (Sent s : all()) {
                    progress |= s.ack().complete(null);
                }
            }
        }
    }

    public static SessionManager sessionManager(ServerClock clock) {
        return new SessionManager(clock, new SecureRandom(), new SessionManager.Limits(64, 10_000, 10_000));
    }

    public static InetSocketAddress endpoint(int port) {
        return new InetSocketAddress("127.0.0.1", port);
    }

    private static final AtomicLong NONCE = new AtomicLong();

    /** Creates and binds a session for {@code userId}. */
    public static Session online(SessionManager sm, String userId, int udpPort) {
        Session s = sm.create(userId, userId.toUpperCase(), endpoint(40_000 + udpPort));
        String nonce = "nonce-" + String.format("%012d", NONCE.incrementAndGet());
        BindResult r = sm.bindUdpEndpoint(s.sessionId(), endpoint(udpPort), nonce,
                BindingProof.compute(s.bindKeyCopy(), s.sessionId(), nonce));
        if (!r.ok()) {
            throw new AssertionError("bind failed: " + r.message());
        }
        return s;
    }
}
