package org.streamcollab.server.app;

import java.net.InetSocketAddress;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.streamcollab.server.presence.PresenceService;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.RouteResult;
import org.streamcollab.server.routing.Router;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.BindResult;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.server.sessions.SessionManager;

/**
 * The server's single consumer of transport events ({@link TransportAdapter.InboundHandler}).
 *
 * <h2>Concurrency model</h2>
 * Each (session, stream) pair has a <em>lane</em>: a bounded FIFO plus at most one running
 * drain task on a virtual thread. Messages of a stream are therefore processed strictly in order,
 * while different streams (global chat, a direct conversation, each file transfer) and different
 * clients are processed in parallel. A file lane blocked on a full relay window does not delay
 * chat lanes: this is the application-level half of avoiding head-of-line blocking.
 *
 * <p>Bounds: {@code inbound_lane_capacity} queued messages per lane and
 * {@code inbound_max_lanes_per_session} lanes per session (idle lanes are evicted first).
 * Exceeding a bound returns BACKPRESSURE instead of allocating.
 *
 * <p>Security checks before any processing: the session must exist, be ACTIVE (UDP bound), and
 * the datagram source must equal the bound endpoint. Only then is the session touched (liveness).
 */
public final class InboundDispatcher implements TransportAdapter.InboundHandler, SessionListener {
    private static final System.Logger LOG = System.getLogger(InboundDispatcher.class.getName());

    private final SessionManager sessions;
    private final Router router;
    private final PresenceService presence;
    private final OutboundSender out;
    private final ExecutorService executor;
    private final int laneCapacity;
    private final int maxLanesPerSession;
    private final Map<String, SessionLanes> lanes = new ConcurrentHashMap<>();

    public InboundDispatcher(SessionManager sessions, Router router, PresenceService presence, OutboundSender out,
                             ExecutorService executor, int laneCapacity, int maxLanesPerSession) {
        this.sessions = sessions;
        this.router = router;
        this.presence = presence;
        this.out = out;
        this.executor = executor;
        this.laneCapacity = laneCapacity;
        this.maxLanesPerSession = maxLanesPerSession;
    }

    // ------------------------------------------------------------------ InboundHandler

    @Override
    public BindResult onBind(String sessionId, InetSocketAddress source, String nonce, String proof) {
        BindResult r = sessions.bindUdpEndpoint(sessionId, source, nonce, proof);
        if (r.ok()) {
            out.sendReliable(r.session(), StreamKey.control(), new Messages.BindOk(r.session().sessionId(),
                    r.session().userId()));
        }
        return r;
    }

    @Override
    public CompletionStage<Void> onMessage(String sessionId, InetSocketAddress source, String streamId,
                                           Messages.Inbound message) {
        Session session = sessions.get(sessionId).orElse(null);
        if (session == null) {
            return failed(ErrorCode.SESSION_EXPIRED, "unknown or expired session");
        }
        if (!session.isActive()) {
            return failed(ErrorCode.PROTOCOL_ERROR, "UDP endpoint not bound");
        }
        if (source == null || !source.equals(session.udpEndpoint())) {
            LOG.log(System.Logger.Level.WARNING, "message for {0} from unbound endpoint {1} rejected", session,
                    source);
            return failed(ErrorCode.PROTOCOL_ERROR, "source endpoint does not match binding; re-bind required");
        }
        sessions.touch(session);
        Lane lane;
        try {
            lane = lanes.computeIfAbsent(sessionId, k -> new SessionLanes()).lane(streamId == null ? "" : streamId);
        } catch (ServerException e) {
            return CompletableFuture.failedFuture(e);
        }
        return lane.submit(() -> handle(session, message));
    }

    @Override
    public void onPeerTimedOut(String sessionId) {
        sessions.expire(sessionId, EndReason.TRANSPORT_TIMEOUT);
    }

    // ------------------------------------------------------------------ processing

    private void handle(Session session, Messages.Inbound message) {
        if (!session.isActive()) {
            throw new ServerException(ErrorCode.SESSION_EXPIRED, "session ended");
        }
        switch (message) {
            case Messages.Heartbeat hb -> presence.onHeartbeat(session, hb);
            case Messages.Logout lo -> sessions.expire(session.sessionId(), EndReason.LOGOUT);
            default -> {
                RouteResult r = router.routeNow(session, message);
                if (!r.accepted()) {
                    LOG.log(System.Logger.Level.DEBUG, "{0} from {1} rejected: {2} {3}",
                            message.getClass().getSimpleName(), session.userId(), r.error(), r.detail());
                }
            }
        }
    }

    @Override
    public void onSessionEnded(Session session, EndReason reason) {
        SessionLanes l = lanes.remove(session.sessionId());
        if (l != null) {
            l.closeAll();
        }
    }

    /** Number of lanes currently held for a session (tests/metrics). */
    public int laneCount(String sessionId) {
        SessionLanes l = lanes.get(sessionId);
        return l == null ? 0 : l.size();
    }

    private static CompletionStage<Void> failed(ErrorCode code, String msg) {
        return CompletableFuture.failedFuture(new ServerException(code, msg));
    }

    // ------------------------------------------------------------------ lanes

    private final class SessionLanes {
        private final Map<String, Lane> byStream = new LinkedHashMap<>();
        private boolean closed;

        synchronized Lane lane(String streamId) {
            if (closed) {
                throw new ServerException(ErrorCode.SESSION_EXPIRED, "session ended");
            }
            Lane l = byStream.get(streamId);
            if (l != null) {
                return l;
            }
            if (byStream.size() >= maxLanesPerSession) {
                for (Iterator<Lane> it = byStream.values().iterator(); it.hasNext(); ) {
                    Lane candidate = it.next();
                    if (candidate.idle()) {
                        candidate.close();
                        it.remove();
                    }
                }
            }
            if (byStream.size() >= maxLanesPerSession) {
                throw new ServerException(ErrorCode.BACKPRESSURE, "too many concurrent streams");
            }
            l = new Lane();
            byStream.put(streamId, l);
            return l;
        }

        synchronized int size() {
            return byStream.size();
        }

        synchronized void closeAll() {
            closed = true;
            byStream.values().forEach(Lane::close);
            byStream.clear();
        }
    }

    private record Task(Runnable work, CompletableFuture<Void> done) {
    }

    /** Bounded serial executor: FIFO queue drained by at most one virtual-thread task at a time. */
    private final class Lane {
        private final ArrayBlockingQueue<Task> queue = new ArrayBlockingQueue<>(laneCapacity);
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private volatile boolean closed;

        CompletionStage<Void> submit(Runnable work) {
            if (closed) {
                return failed(ErrorCode.SESSION_EXPIRED, "session ended");
            }
            Task t = new Task(work, new CompletableFuture<>());
            if (!queue.offer(t)) {
                return failed(ErrorCode.BACKPRESSURE, "stream queue full; transport exceeded advertised credit");
            }
            schedule();
            return t.done();
        }

        boolean idle() {
            return queue.isEmpty() && !scheduled.get();
        }

        void close() {
            closed = true;
            Task t;
            while ((t = queue.poll()) != null) {
                t.done().completeExceptionally(new ServerException(ErrorCode.SESSION_EXPIRED, "session ended"));
            }
        }

        private void schedule() {
            if (scheduled.compareAndSet(false, true)) {
                try {
                    executor.execute(this::drain);
                } catch (RuntimeException e) { // executor shut down
                    scheduled.set(false);
                    close();
                }
            }
        }

        private void drain() {
            while (true) {
                Task t;
                while ((t = queue.poll()) != null) {
                    if (closed) {
                        t.done().completeExceptionally(new ServerException(ErrorCode.SESSION_EXPIRED, "session ended"));
                        continue;
                    }
                    try {
                        t.work().run();
                        t.done().complete(null);
                    } catch (ServerException e) {
                        t.done().completeExceptionally(e);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.ERROR, "unexpected error while handling inbound message", e);
                        t.done().completeExceptionally(new ServerException(ErrorCode.PROTOCOL_ERROR, "internal error"));
                    }
                }
                scheduled.set(false);
                // Re-check: a submit may have enqueued after poll() returned null but before the flag reset.
                if (queue.isEmpty() || !scheduled.compareAndSet(false, true)) {
                    return;
                }
            }
        }
    }
}
