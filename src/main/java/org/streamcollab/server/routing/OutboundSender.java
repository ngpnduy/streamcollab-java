package org.streamcollab.server.routing;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;

/**
 * Bounded admission in front of {@link OutboundPort}, one gate per recipient session.
 *
 * <p>Each gate allows {@code windowPerSession} messages in flight (handed to the transport and
 * not yet ACKed by the peer) plus a FIFO overflow queue of {@code queuePerSession} messages. A
 * message leaves the queue only when an in-flight message completes, so per-session order is kept
 * and server memory per recipient never exceeds {@code window + queue} messages.
 *
 * <h2>Two admission classes</h2>
 * <ul>
 *   <li>{@link #sendReliable} — chat deliveries and chat receipts. Never silently dropped: the
 *       message is sent or queued. If the queue is full the recipient is a <em>slow consumer</em>:
 *       the overload handler is invoked (the server ends that session with
 *       {@link EndReason#SLOW_CONSUMER}) and the call returns {@code false}. So every message is
 *       either delivered by the reliable transport or its recipient is disconnected — never "accepted
 *       but quietly skipped".</li>
 *   <li>{@link #trySend} — superseding or best-effort messages (presence snapshots, heartbeat
 *       replies, error notices). Admitted only when a window slot is free and nothing is queued;
 *       otherwise refused and counted. Presence is re-sent periodically, so a refused snapshot
 *       converges.</li>
 * </ul>
 * {@link #sendUnchecked} bypasses the gate for traffic bounded elsewhere: file chunks (relay window
 * per transfer) and file control messages (a handful per transfer, bounded by the transfer caps).
 */
public final class OutboundSender implements SessionListener {
    private static final System.Logger LOG = System.getLogger(OutboundSender.class.getName());

    private record Item(Session target, StreamKey stream, Messages.Outbound message) {
    }

    /** Per-session admission state, guarded by its own monitor. */
    private static final class Gate {
        int freeSlots;
        final ArrayDeque<Item> queue = new ArrayDeque<>();
        boolean closed;

        Gate(int window) {
            this.freeSlots = window;
        }
    }

    private final OutboundPort port;
    private final int windowPerSession;
    private final int queuePerSession;
    private final Map<String, Gate> gates = new ConcurrentHashMap<>();
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong overloads = new AtomicLong();
    private volatile Consumer<Session> overloadHandler = s -> { };

    void finishStream(Session target, StreamKey stream) {
        port.finishStream(target, stream);
    }

    public OutboundSender(OutboundPort port, int windowPerSession, int queuePerSession) {
        if (windowPerSession < 1 || queuePerSession < 0) {
            throw new IllegalArgumentException("invalid outbound bounds");
        }
        this.port = port;
        this.windowPerSession = windowPerSession;
        this.queuePerSession = queuePerSession;
    }

    /** Called (outside any gate lock) when a reliable message does not fit a recipient's queue. */
    public void setOverloadHandler(Consumer<Session> handler) {
        this.overloadHandler = handler;
    }

    /**
     * Sends or queues a message that must not be lost while the recipient stays online.
     *
     * @return false if the recipient is offline or overloaded (overload handler already invoked)
     */
    public boolean sendReliable(Session target, StreamKey stream, Messages.Outbound message) {
        if (target == null || !target.isActive()) {
            return false;
        }
        Gate gate = gate(target);
        Item item = new Item(target, stream, message);
        boolean sendNow;
        synchronized (gate) {
            if (gate.closed) {
                return false;
            }
            if (gate.freeSlots > 0 && gate.queue.isEmpty()) {
                gate.freeSlots--;
                sendNow = true;
            } else if (gate.queue.size() < queuePerSession) {
                gate.queue.addLast(item);
                sendNow = false;
            } else {
                overloads.incrementAndGet();
                sendNow = false;
                item = null;
            }
        }
        if (item == null) {
            LOG.log(System.Logger.Level.WARNING, "outbound queue full for {0}: slow consumer", target);
            overloadHandler.accept(target);
            return false;
        }
        if (sendNow) {
            dispatch(gate, item);
        }
        return true;
    }

    /**
     * Best-effort send for superseding messages; never queues.
     *
     * @return false if the target is not active or its window is busy
     */
    public boolean trySend(Session target, StreamKey stream, Messages.Outbound message) {
        if (target == null || !target.isActive()) {
            return false;
        }
        Gate gate = gate(target);
        synchronized (gate) {
            if (gate.closed || gate.freeSlots == 0 || !gate.queue.isEmpty()) {
                refused.incrementAndGet();
                return false;
            }
            gate.freeSlots--;
        }
        dispatch(gate, new Item(target, stream, message));
        return true;
    }

    /** Ungated send for traffic bounded by other means (see class comment). */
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

    /**
     * Sends {@code first} and then, as each send completes, the next queued item. Loops instead of
     * recursing when the transport completes synchronously, so a long queue cannot overflow the stack.
     */
    private void dispatch(Gate gate, Item first) {
        Item item = first;
        while (item != null) {
            CompletableFuture<Void> f = invoke(item.target(), item.stream(), item.message()).toCompletableFuture();
            if (!f.isDone()) {
                f.whenComplete((ok, err) -> {
                    logFailure(err);
                    dispatch(gate, next(gate));
                });
                return;
            }
            if (f.isCompletedExceptionally()) {
                f.exceptionally(err -> {
                    logFailure(err);
                    return null;
                });
            }
            item = next(gate);
        }
    }

    /** Frees the completed slot or hands it directly to the next queued item. */
    private Item next(Gate gate) {
        synchronized (gate) {
            Item n = gate.closed ? null : gate.queue.pollFirst();
            if (n == null) {
                gate.freeSlots++;
            }
            return n;
        }
    }

    private static void logFailure(Throwable err) {
        if (err != null) {
            LOG.log(System.Logger.Level.DEBUG, "outbound send failed: {0}", err.toString());
        }
    }

    private Gate gate(Session target) {
        return gates.computeIfAbsent(target.sessionId(), k -> new Gate(windowPerSession));
    }

    public long refusedCount() {
        return refused.get();
    }

    public long overloadCount() {
        return overloads.get();
    }

    /** Messages currently in flight for a session (tests/metrics). */
    public int inFlight(Session session) {
        Gate g = gates.get(session.sessionId());
        if (g == null) {
            return 0;
        }
        synchronized (g) {
            return windowPerSession - g.freeSlots;
        }
    }

    /** Messages waiting in a session's overflow queue (tests/metrics). */
    public int queued(Session session) {
        Gate g = gates.get(session.sessionId());
        if (g == null) {
            return 0;
        }
        synchronized (g) {
            return g.queue.size();
        }
    }

    @Override
    public void onSessionEnded(Session session, EndReason reason) {
        Gate g = gates.remove(session.sessionId());
        if (g != null) {
            synchronized (g) {
                g.closed = true;
                g.queue.clear();
            }
        }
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
