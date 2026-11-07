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
 *   <li><b>IDs.</b> {@code message_id} must be unique per sending client only. Recipients see the
 *       server-namespaced {@link Messages#deliveryId} ({@code sender:message_id}) and echo it in their
 *       receipt, so equal local IDs from different senders never collide or get misattributed.</li>
 *   <li><b>Duplicates.</b> The first CHAT_SEND of a (session, message_id) atomically claims the ID
 *       ({@link Dedup#claim}); only the claiming call routes. A concurrent or later duplicate is not
 *       routed again: it gets the latest receipt re-sent, or nothing while the original is still
 *       being processed (the original's receipt follows).</li>
 *   <li><b>GLOBAL.</b> Queued reliably for every other ACTIVE session, then the sender gets
 *       {@code ACCEPTED_BY_SERVER} meaning "accepted and queued for everyone online now". A recipient
 *       either receives it or is disconnected as a slow consumer; nothing is silently skipped. Global
 *       chat has no per-recipient delivery receipt (baseline).</li>
 *   <li><b>DIRECT.</b> Recipient offline: {@code FAILED/PEER_OFFLINE}. Otherwise
 *       {@code ACCEPTED_BY_SERVER} is sent first, then CHAT_DELIVER to the recipient only. Only a
 *       receipt from that recipient's session completes it, as {@code DELIVERED_TO_RECIPIENT}.</li>
 *   <li><b>Exactly one final outcome.</b> A pending entry is removed with
 *       {@code ConcurrentHashMap.remove(key, value)}: receipt, timeout or recipient session end. The
 *       deadline is checked when the receipt is processed (not only by the sweep): a receipt at or after
 *       the deadline yields {@code FAILED/TIMEOUT}.</li>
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

    private record Pending(String deliveryId, String messageId, String senderSessionId, String senderUserId,
                           String recipientSessionId, String recipientUserId, long deadlineNanos) {
    }

    /** Result of {@link Dedup#claim}: {@code won} or the receipt to repeat (null while processing). */
    record Claim(boolean won, ChatReceipt previous) {
    }

    /**
     * Per-session duplicate suppression. Entries are PROCESSING (receipt null) until routing finishes.
     * A PROCESSING entry is never evicted, so an in-flight message cannot be routed twice even when the
     * window is full; the map can exceed its capacity only by the number of concurrently routed messages.
     */
    static final class Dedup {
        private static final Object PROCESSING = new Object();
        private final int capacity;
        private final LinkedHashMap<String, Object> map = new LinkedHashMap<>(64, 0.75f, false);

        Dedup(int capacity) {
            this.capacity = capacity;
        }

        /** Atomic check-and-claim. */
        synchronized Claim claim(String messageId) {
            Object v = map.get(messageId);
            if (v != null) {
                return new Claim(false, v == PROCESSING ? null : (ChatReceipt) v);
            }
            map.put(messageId, PROCESSING);
            evict();
            return new Claim(true, null);
        }

        /** Records the outcome. An ACCEPTED receipt never overwrites a final one (DELIVERED/FAILED). */
        synchronized void record(String messageId, ChatReceipt receipt) {
            Object v = map.get(messageId);
            if (v == null && !map.containsKey(messageId)) {
                return; // evicted or never claimed
            }
            if (v instanceof ChatReceipt old && old.status() != ChatStatus.ACCEPTED_BY_SERVER
                    && receipt.status() == ChatStatus.ACCEPTED_BY_SERVER) {
                return;
            }
            map.put(messageId, receipt);
            evict();
        }

        /** Forgets a claim so a retry is evaluated again (retryable failures). */
        synchronized void release(String messageId) {
            map.remove(messageId);
        }

        private void evict() {
            var it = map.entrySet().iterator();
            while (map.size() > capacity && it.hasNext()) {
                if (it.next().getValue() != PROCESSING) {
                    it.remove();
                }
            }
        }
    }

    private final SessionManager sessions;
    private final OutboundSender out;
    private final ServerClock clock;
    private final Limits limits;
    /** Keyed by delivery ID ({@code sender:message_id}). */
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
            // Not claimable: answer without caching.
            sendToSender(sender, StreamKey.control(), new ChatReceipt(Messages.validId(msg.messageId())
                    ? msg.messageId() : "invalid", null, ChatStatus.FAILED, ErrorCode.INVALID_REQUEST));
            return RouteResult.rejected(ErrorCode.INVALID_REQUEST, "invalid message_id or target");
        }
        Dedup d = dedup.computeIfAbsent(sender.sessionId(), k -> new Dedup(limits.dedupWindow()));
        Claim claim = d.claim(msg.messageId());
        if (!claim.won()) {
            if (claim.previous() != null) {
                sendToSender(sender, streamFor(sender.userId(), msg.target()), claim.previous());
            }
            return RouteResult.ignored("duplicate CHAT_SEND");
        }
        boolean settled = false;
        try {
            RouteResult r = routeClaimed(sender, msg, d);
            settled = true;
            return r;
        } finally {
            if (!settled) {
                d.release(msg.messageId()); // unexpected exception: allow a retry
            }
        }
    }

    private RouteResult routeClaimed(Session sender, ChatSend msg, Dedup d) {
        String text = msg.text();
        if (text == null || text.isEmpty() || text.indexOf('\0') >= 0
                || text.getBytes(StandardCharsets.UTF_8).length > limits.maxTextBytes()) {
            return fail(sender, msg, d, ErrorCode.INVALID_REQUEST,
                    "text must be 1.." + limits.maxTextBytes() + " UTF-8 bytes", false);
        }
        return msg.target().kind() == TargetKind.GLOBAL ? routeGlobal(sender, msg, d) : routeDirect(sender, msg, d);
    }

    private RouteResult routeGlobal(Session sender, ChatSend msg, Dedup d) {
        ChatDeliver deliver = new ChatDeliver(Messages.deliveryId(sender.userId(), msg.messageId()),
                sender.userId(), Target.global(), msg.text(), clock.now());
        int queued = 0;
        int disconnected = 0;
        for (Session r : sessions.activeSessions()) {
            if (r.sessionId().equals(sender.sessionId())) {
                continue;
            }
            if (out.sendReliable(r, StreamKey.globalChat(), deliver)) {
                queued++;
            } else if (!r.isActive()) {
                disconnected++; // slow consumer was disconnected by the overload handler
            }
        }
        if (disconnected > 0) {
            LOG.log(System.Logger.Level.WARNING, "global {0} from {1}: {2} slow recipient(s) disconnected",
                    msg.messageId(), sender.userId(), disconnected);
        }
        ChatReceipt accepted = new ChatReceipt(msg.messageId(), null, ChatStatus.ACCEPTED_BY_SERVER, null);
        d.record(msg.messageId(), accepted);
        sendToSender(sender, StreamKey.globalChat(), accepted);
        LOG.log(System.Logger.Level.DEBUG, "global {0} from {1} -> {2} recipients", msg.messageId(), sender.userId(),
                queued);
        return RouteResult.ok();
    }

    private RouteResult routeDirect(Session sender, ChatSend msg, Dedup d) {
        String to = msg.target().userId();
        if (to.equals(sender.userId())) {
            return fail(sender, msg, d, ErrorCode.INVALID_REQUEST, "cannot send a direct message to yourself", false);
        }
        Optional<Session> recipient = sessions.activeSessionForUser(to);
        if (recipient.isEmpty()) {
            return fail(sender, msg, d, ErrorCode.PEER_OFFLINE, "recipient is offline", true);
        }
        AtomicInteger count = pendingPerSender.computeIfAbsent(sender.sessionId(), k -> new AtomicInteger());
        if (count.incrementAndGet() > limits.maxPendingPerSender()) {
            count.decrementAndGet();
            return fail(sender, msg, d, ErrorCode.BACKPRESSURE, "too many undelivered direct messages", true);
        }
        Session r = recipient.get();
        String deliveryId = Messages.deliveryId(sender.userId(), msg.messageId());
        long deadline = clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.receiptTimeoutMs());
        Pending p = new Pending(deliveryId, msg.messageId(), sender.sessionId(), sender.userId(), r.sessionId(),
                r.userId(), deadline);
        if (pending.putIfAbsent(deliveryId, p) != null) {
            // Same sender re-used an ID that is still pending (dedup window already evicted it).
            count.decrementAndGet();
            return fail(sender, msg, d, ErrorCode.INVALID_REQUEST, "message_id still pending", false);
        }
        StreamKey stream = StreamKey.direct(sender.userId(), to);
        // ACCEPTED goes out before the delivery so the sender never sees DELIVERED before ACCEPTED.
        ChatReceipt accepted = new ChatReceipt(msg.messageId(), to, ChatStatus.ACCEPTED_BY_SERVER, null);
        d.record(msg.messageId(), accepted);
        sendToSender(sender, stream, accepted);
        if (!sender.isActive()) {
            finish(p); // sender itself was disconnected as a slow consumer
            return RouteResult.rejected(ErrorCode.BACKPRESSURE, "sender disconnected");
        }
        ChatDeliver deliver = new ChatDeliver(deliveryId, sender.userId(), Target.direct(to), msg.text(),
                clock.now());
        if (!out.sendReliable(r, stream, deliver) && finish(p)) {
            // Recipient went offline meanwhile (if it was overloaded, onSessionEnded already reported it).
            ChatReceipt failed = new ChatReceipt(msg.messageId(), to, ChatStatus.FAILED, ErrorCode.PEER_OFFLINE);
            d.record(msg.messageId(), failed);
            sendToSender(sender, stream, failed);
            return RouteResult.rejected(ErrorCode.PEER_OFFLINE, "recipient went offline");
        }
        return RouteResult.ok();
    }

    /** CHAT_RECEIPT from a recipient agent; {@code message_id} is the delivery ID it received. */
    public RouteResult onChatReceipt(Session from, ChatReceipt receipt) {
        if (receipt.status() != ChatStatus.DELIVERED_TO_RECIPIENT || receipt.messageId() == null
                || receipt.messageId().length() > 128) {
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
        if (clock.nanoTime() - p.deadlineNanos() >= 0) {
            // Deadline passed before the sweep ran: timeout still wins.
            if (finish(p)) {
                notifySender(p, new ChatReceipt(p.messageId(), p.recipientUserId(), ChatStatus.FAILED,
                        ErrorCode.TIMEOUT));
            }
            return RouteResult.rejected(ErrorCode.TIMEOUT, "receipt arrived after the deadline");
        }
        if (!finish(p)) {
            return RouteResult.ignored("already finished");
        }
        notifySender(p, new ChatReceipt(p.messageId(), p.recipientUserId(), ChatStatus.DELIVERED_TO_RECIPIENT, null));
        return RouteResult.ok();
    }

    /** Fails pending direct messages whose deadline is reached (same boundary as onChatReceipt). */
    public int sweep() {
        long now = clock.nanoTime();
        int n = 0;
        for (Pending p : List.copyOf(pending.values())) {
            if (now - p.deadlineNanos() >= 0 && finish(p)) {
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
        if (!pending.remove(p.deliveryId(), p)) {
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
            d.record(p.messageId(), receipt);
        }
        sessions.get(p.senderSessionId()).ifPresent(s ->
                sendToSender(s, StreamKey.direct(p.senderUserId(), p.recipientUserId()), receipt));
    }

    /** Receipts are reliable and bounded: a sender that cannot absorb them is a slow consumer. */
    private void sendToSender(Session sender, StreamKey stream, ChatReceipt receipt) {
        out.sendReliable(sender, stream, receipt);
    }

    private RouteResult fail(Session sender, ChatSend msg, Dedup d, ErrorCode code, String detail,
                             boolean retryable) {
        ChatReceipt failed = new ChatReceipt(msg.messageId(), msg.target().userId(), ChatStatus.FAILED, code);
        if (retryable) {
            d.release(msg.messageId()); // a retry with the same message_id is evaluated again
        } else {
            d.record(msg.messageId(), failed);
        }
        sendToSender(sender, streamFor(sender.userId(), msg.target()), failed);
        return RouteResult.rejected(code, detail);
    }

    private static StreamKey streamFor(String senderId, Target target) {
        return target.kind() == TargetKind.GLOBAL ? StreamKey.globalChat()
                : StreamKey.direct(senderId, target.userId());
    }
}
