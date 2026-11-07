package org.streamcollab.server.routing;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;

/**
 * Bounded admission in front of {@link OutboundPort}.
 *
 * <p>Each recipient session has a fixed number of in-flight message permits. A permit is taken
 * before handing a message to the transport and returned when the transport reports the
 * recipient's ACK (or failure). A slow or vanished recipient therefore holds at most
 * {@code permitsPerSession} chat/control messages in server memory; further messages to it are
 * refused with BACKPRESSURE instead of queueing without limit.
 *
 * <p>File chunks are not gated here; {@link FileRelay} applies a per-transfer window instead, so
 * file data blocks the sending stream (backpressure) rather than being dropped.
 */
public final class OutboundSender implements SessionListener {
    private static final System.Logger LOG = System.getLogger(OutboundSender.class.getName());

    private final OutboundPort port;
    private final int permitsPerSession;
    private final Map<String, Semaphore> gates = new ConcurrentHashMap<>();
    private final AtomicLong refused = new AtomicLong();

    public OutboundSender(OutboundPort port, int permitsPerSession) {
        if (permitsPerSession < 1) {
            throw new IllegalArgumentException("permitsPerSession");
        }
        this.port = port;
        this.permitsPerSession = permitsPerSession;
    }

    /**
     * Non-blocking admission of a chat/control message to an ACTIVE session.
     *
     * @return false if the target is not active or its outbound window is full
     */
    public boolean trySend(Session target, StreamKey stream, Messages.Outbound message) {
        if (target == null || !target.isActive()) {
            return false;
        }
        Semaphore gate = gates.computeIfAbsent(target.sessionId(), k -> new Semaphore(permitsPerSession));
        if (!gate.tryAcquire()) {
            refused.incrementAndGet();
            LOG.log(System.Logger.Level.DEBUG, "outbound window full for {0}", target);
            return false;
        }
        CompletionStage<Void> stage = invoke(target, stream, message);
        stage.whenComplete((ok, err) -> {
            gate.release();
            if (err != null) {
                LOG.log(System.Logger.Level.DEBUG, "send to {0} failed: {1}", target, err.toString());
            }
        });
        return true;
    }

    /**
     * Ungated send for messages whose count is bounded by other means (file control messages
     * bounded by the number of transfers; file chunks bounded by the relay window).
     */
    public CompletionStage<Void> sendUnchecked(Session target, StreamKey stream, Messages.Outbound message) {
        if (target == null || !target.isActive()) {
            return CompletableFuture.failedFuture(new ServerException(ErrorCode.PEER_OFFLINE, "recipient offline"));
        }
        return invoke(target, stream, message);
    }

    /** Best-effort final message to a session that has just ended (e.g. SESSION_ENDED). */
    public CompletionStage<Void> sendFinal(Session target, Messages.Outbound message) {
        if (target.udpEndpoint() == null) {
            return CompletableFuture.completedFuture(null);
        }
        return invoke(target, StreamKey.control(), message);
    }

    public long refusedCount() {
        return refused.get();
    }

    /** In-flight messages currently admitted for a session (for tests/metrics). */
    public int inFlight(Session session) {
        Semaphore s = gates.get(session.sessionId());
        return s == null ? 0 : permitsPerSession - s.availablePermits();
    }

    @Override
    public void onSessionEnded(Session session, EndReason reason) {
        gates.remove(session.sessionId());
    }

    private CompletionStage<Void> invoke(Session target, StreamKey stream, Messages.Outbound message) {
        try {
            CompletionStage<Void> stage = port.send(target, stream, message);
            return stage != null ? stage : CompletableFuture.completedFuture(null);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
