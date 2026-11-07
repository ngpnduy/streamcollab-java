package org.streamcollab.server.routing;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.streamcollab.server.routing.Messages.ChatDeliver;
import org.streamcollab.server.routing.Messages.ChatReceipt;
import org.streamcollab.server.routing.Messages.ChatSend;
import org.streamcollab.server.routing.Messages.ChatStatus;
import org.streamcollab.server.routing.Messages.Target;
import org.streamcollab.server.routing.Messages.TargetKind;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.server.sessions.SessionManager;

/**
 * Global and direct chat routing with application-level receipts.
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li>Sender identity is the authenticated session's user; payloads cannot name a sender.</li>
 *   <li>GLOBAL: fan-out to every other ACTIVE session; the sender gets
 *       {@code ACCEPTED_BY_SERVER}. A recipient whose outbound window is full misses the message
 *       (counted, logged) rather than growing server memory.</li>
 *   <li>DIRECT: recipient must be online, else {@code FAILED/PEER_OFFLINE}. The server answers
 *       {@code ACCEPTED_BY_SERVER}, forwards CHAT_DELIVER only to the recipient, and records a
 *       pending entry. Only a CHAT_RECEIPT coming from that recipient's session completes it and
 *       is forwarded to the sender as {@code DELIVERED_TO_RECIPIENT}.</li>
 *   <li>Each pending entry ends exactly once ({@code ConcurrentHashMap.remove(key, value)}):
 *       receipt, timeout ({@code FAILED/TIMEOUT}) or recipient session end
 *       ({@code FAILED/PEER_OFFLINE}). A late receipt after timeout is ignored: timeout wins.</li>
 *   <li>Duplicate CHAT_SEND (same sender + message_id, e.g. agent retry) is not re-delivered;
 *       the latest receipt is re-sent instead. The dedup window is bounded per session.</li>
 * </ul>
 */
public final class ChatRouter implements SessionListener {
    private static final System.Logger LOG = System.getLogger(ChatRouter.class.getName());

    public record Limits(int maxTextBytes, long receiptTimeoutMs, int maxPendingPerSender, int dedupWindow) {
        public Limits {
            if (maxTextBytes < 1 || receiptTimeoutMs < 1 || maxPendingPerSender < 1 || dedupWindow < 1) {
                throw new IllegalArgumentException("invalid chat limits");
            }
        }
    }

    private record Pending(String messageId, String senderSessionId, String senderUserId, String recipientSessionId,
                           String recipientUserId, long deadlineNanos) {
    }

    /** Bounded per-session record of the last receipt sent for each message_id. */
    private static final class Dedup {
        private final Map<String, ChatReceipt> map;

        Dedup(int capacity) {
            this.map = new LinkedHashMap<>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ChatReceipt> eldest) {
                    return size() > capacity;
                }
            };
        }

        synchronized ChatReceipt get(String id) {
            return map.get(id);
        }

        synchronized void put(String id, ChatReceipt receipt) {
            map.put(id, receipt);
        }

        synchronized void updateIfPresent(String id, ChatReceipt receipt) {
            if (map.containsKey(id)) {
                map.put(id, receipt);
            }
        }
    }

    private final SessionManager sessions;
    private final OutboundSender out;
    private final ServerClock clock;
    private final Limits limits;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> pendingPerSender = new ConcurrentHashMap<>();
    private final Map<String, Dedup> dedup = new ConcurrentHashMap<>();

    public ChatRouter(SessionManager sessions, OutboundSender out, ServerClock clock, Limits limits) {
        this.sessions = sessions;
        this.out = out;
        this.clock = clock;
        this.limits = limits;
    }

    public RouteResult onChatSend(Session sender, ChatSend msg) {
        if (!Messages.validId(msg.messageId()) || msg.target() == null) {
            return reply(sender, msg, null, ErrorCode.INVALID_REQUEST, "invalid message_id or target", false);
        }
        Dedup d = dedup.computeIfAbsent(sender.sessionId(), k -> new Dedup(limits.dedupWindow()));
        ChatReceipt previous = d.get(msg.messageId());
        if (previous != null) {
            out.sendUnchecked(sender, streamFor(sender.userId(), msg.target()), previous);
            return RouteResult.ignored("duplicate CHAT_SEND");
        }
        String text = msg.text();
        if (text == null || text.isEmpty() || text.indexOf('\0') >= 0
                || text.getBytes(StandardCharsets.UTF_8).length > limits.maxTextBytes()) {
            return reply(sender, msg, d, ErrorCode.INVALID_REQUEST,
                    "text must be 1.." + limits.maxTextBytes() + " UTF-8 bytes", false);
        }
        return msg.target().kind() == TargetKind.GLOBAL ? routeGlobal(sender, msg, d) : routeDirect(sender, msg, d);
    }

    private RouteResult routeGlobal(Session sender, ChatSend msg, Dedup d) {
        ChatDeliver deliver = new ChatDeliver(msg.messageId(), sender.userId(), Target.global(), msg.text(),
                clock.now());
        int delivered = 0;
        int dropped = 0;
        List<Session> recipients = sessions.activeSessions();
        for (Session r : recipients) {
            if (r.sessionId().equals(sender.sessionId())) {
                continue;
            }
            if (out.trySend(r, StreamKey.globalChat(), deliver)) {
                delivered++;
            } else {
                dropped++;
            }
        }
        if (dropped > 0) {
            LOG.log(System.Logger.Level.WARNING, "global message {0} from {1}: {2} recipient(s) skipped (backpressure)",
                    msg.messageId(), sender.userId(), dropped);
        }
        ChatReceipt accepted = new ChatReceipt(msg.messageId(), null, ChatStatus.ACCEPTED_BY_SERVER, null);
        d.put(msg.messageId(), accepted);
        out.sendUnchecked(sender, StreamKey.globalChat(), accepted);
        LOG.log(System.Logger.Level.DEBUG, "global {0} from {1} -> {2} recipients", msg.messageId(), sender.userId(),
                delivered);
        return RouteResult.ok();
    }

    private RouteResult routeDirect(Session sender, ChatSend msg, Dedup d) {
        String to = msg.target().userId();
        if (to.equals(sender.userId())) {
            return reply(sender, msg, d, ErrorCode.INVALID_REQUEST, "cannot send a direct message to yourself", false);
        }
        Optional<Session> recipient = sessions.activeSessionForUser(to);
        if (recipient.isEmpty()) {
            return reply(sender, msg, d, ErrorCode.PEER_OFFLINE, "recipient is offline", true);
        }
        AtomicInteger count = pendingPerSender.computeIfAbsent(sender.sessionId(), k -> new AtomicInteger());
        if (count.incrementAndGet() > limits.maxPendingPerSender()) {
            count.decrementAndGet();
            return reply(sender, msg, d, ErrorCode.BACKPRESSURE, "too many undelivered direct messages", true);
        }
        Session r = recipient.get();
        long deadline = clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.receiptTimeoutMs());
        Pending p = new Pending(msg.messageId(), sender.sessionId(), sender.userId(), r.sessionId(), r.userId(),
                deadline);
        if (pending.putIfAbsent(msg.messageId(), p) != null) {
            count.decrementAndGet();
            // message_id collides with another sender's pending message: IDs must be unique (UUID).
            return reply(sender, msg, d, ErrorCode.INVALID_REQUEST, "message_id already in use", false);
        }
        StreamKey stream = StreamKey.direct(sender.userId(), to);
        ChatDeliver deliver = new ChatDeliver(msg.messageId(), sender.userId(), Target.direct(to), msg.text(),
                clock.now());
        if (!out.trySend(r, stream, deliver)) {
            finish(p);
            return reply(sender, msg, d, ErrorCode.BACKPRESSURE, "recipient is not keeping up", true);
        }
        ChatReceipt accepted = new ChatReceipt(msg.messageId(), to, ChatStatus.ACCEPTED_BY_SERVER, null);
        d.put(msg.messageId(), accepted);
        out.sendUnchecked(sender, stream, accepted);
        return RouteResult.ok();
    }

    /** CHAT_RECEIPT from a recipient agent. */
    public RouteResult onChatReceipt(Session from, ChatReceipt receipt) {
        if (receipt.status() != ChatStatus.DELIVERED_TO_RECIPIENT || !Messages.validId(receipt.messageId())) {
            return RouteResult.rejected(ErrorCode.INVALID_REQUEST, "clients may only send DELIVERED_TO_RECIPIENT");
        }
        Pending p = pending.get(receipt.messageId());
        if (p == null) {
            return RouteResult.ignored("late or duplicate receipt");
        }
        if (!p.recipientSessionId().equals(from.sessionId())) {
            LOG.log(System.Logger.Level.WARNING, "receipt for {0} from non-recipient {1} ignored",
                    receipt.messageId(), from);
            return RouteResult.rejected(ErrorCode.INVALID_REQUEST, "receipt not from the recipient");
        }
        if (!finish(p)) {
            return RouteResult.ignored("already finished");
        }
        ChatReceipt delivered = new ChatReceipt(p.messageId(), p.recipientUserId(),
                ChatStatus.DELIVERED_TO_RECIPIENT, null);
        notifySender(p, delivered);
        return RouteResult.ok();
    }

    /** Fails pending direct messages whose receipt deadline passed. */
    public int sweep() {
        long now = clock.nanoTime();
        int n = 0;
        for (Pending p : List.copyOf(pending.values())) {
            if (now - p.deadlineNanos() > 0 && finish(p)) {
                notifySender(p, new ChatReceipt(p.messageId(), p.recipientUserId(), ChatStatus.FAILED,
                        ErrorCode.TIMEOUT));
                n++;
            }
        }
        return n;
    }

    public int pendingCount() {
        return pending.size();
    }

    @Override
    public void onSessionEnded(Session session, EndReason reason) {
        for (Pending p : List.copyOf(pending.values())) {
            if (p.recipientSessionId().equals(session.sessionId()) && finish(p)) {
                notifySender(p, new ChatReceipt(p.messageId(), p.recipientUserId(), ChatStatus.FAILED,
                        ErrorCode.PEER_OFFLINE));
            } else if (p.senderSessionId().equals(session.sessionId())) {
                finish(p);
            }
        }
        pendingPerSender.remove(session.sessionId());
        dedup.remove(session.sessionId());
    }

    /** Removes a pending entry exactly once. */
    private boolean finish(Pending p) {
        if (!pending.remove(p.messageId(), p)) {
            return false;
        }
        AtomicInteger c = pendingPerSender.get(p.senderSessionId());
        if (c != null) {
            c.decrementAndGet();
        }
        return true;
    }

    private void notifySender(Pending p, ChatReceipt receipt) {
        Dedup d = dedup.get(p.senderSessionId());
        if (d != null) {
            d.updateIfPresent(p.messageId(), receipt);
        }
        sessions.get(p.senderSessionId()).ifPresent(s ->
                out.sendUnchecked(s, StreamKey.direct(p.senderUserId(), p.recipientUserId()), receipt));
    }

    private RouteResult reply(Session sender, ChatSend msg, Dedup d, ErrorCode code, String detail,
                              boolean retryable) {
        String recipient = msg.target() != null ? msg.target().userId() : null;
        ChatReceipt failed = new ChatReceipt(msg.messageId(), recipient, ChatStatus.FAILED, code);
        // Retryable failures are not cached, so a retry with the same message_id is evaluated again.
        if (d != null && !retryable && Messages.validId(msg.messageId())) {
            d.put(msg.messageId(), failed);
        }
        StreamKey stream = msg.target() != null ? streamFor(sender.userId(), msg.target()) : StreamKey.control();
        out.sendUnchecked(sender, stream, failed);
        return RouteResult.rejected(code, detail);
    }

    private static StreamKey streamFor(String senderId, Target target) {
        return target.kind() == TargetKind.GLOBAL ? StreamKey.globalChat()
                : StreamKey.direct(senderId, target.userId());
    }
}
