package org.streamcollab.server.routing;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.streamcollab.server.routing.Messages.FileAccept;
import org.streamcollab.server.routing.Messages.FileCancel;
import org.streamcollab.server.routing.Messages.FileChunk;
import org.streamcollab.server.routing.Messages.FileComplete;
import org.streamcollab.server.routing.Messages.FileFinish;
import org.streamcollab.server.routing.Messages.FileOffer;
import org.streamcollab.server.routing.Messages.FileOfferNotice;
import org.streamcollab.server.routing.Messages.FileReject;
import org.streamcollab.server.routing.RelayTransfer.State;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.server.sessions.SessionManager;

/**
 * Relays file control and data between an authorized sender/recipient pair.
 *
 * <h2>Authorization</h2>
 * The FILE_OFFER routing envelope fixes the pair. Afterwards ACCEPT/REJECT/COMPLETE are only
 * accepted from the recipient session and CHUNK/FINISH only from the sender session; CANCEL from
 * either. Changing a payload field cannot redirect a transfer.
 *
 * <h2>Bounded relay and backpressure</h2>
 * Each transfer has a window of {@code max(1, min(maxWindowChunks, windowBytes / chunk_size))} chunks. Forwarding a chunk
 * takes a permit that is released when the recipient's transport ACKs it. With the window full, the sender's file-stream
 * lane blocks (on its virtual thread) for up to {@code admissionTimeoutMs}; meanwhile the lane's
 * bounded queue fills and the transport stops granting credit to the sender, so the slowdown
 * propagates back to the sender. Server memory per transfer is bounded by {@code windowBytes} (or one
 * chunk if a chunk is larger), independent of the negotiated chunk size. If the recipient never drains, the transfer fails with
 * BACKPRESSURE and both sides receive FILE_CANCEL. The server never reassembles the file.
 *
 * <h2>Validation</h2>
 * {@code offset == chunk_index * chunk_size}, {@code 0 < len <= chunk_size},
 * {@code offset + len <= size_bytes}, and every non-final chunk is full. FILE_COMPLETE must carry
 * the offered SHA-256; a mismatch fails the transfer with HASH_MISMATCH.
 *
 * <h2>Late and duplicate messages</h2>
 * Terminal transfers are kept as tombstones for a while so late messages are recognized and
 * ignored; duplicate ACCEPT/FINISH/CANCEL are idempotent; transfer IDs are never reused.
 */
public final class FileRelay implements SessionListener {
    private static final System.Logger LOG = System.getLogger(FileRelay.class.getName());

    /**
     * @param windowBytes     relay memory budget per transfer; the window holds
     *                        {@code max(1, min(maxWindowChunks, windowBytes / chunk_size))} chunks, so memory stays
     *                        bounded in bytes whatever chunk size the file service negotiates
     * @param maxWindowChunks cap in messages, so relayed chunks fit the transport's per-peer pending-message
     *                        budget (Member 1: 32 messages / 1 MiB per peer)
     */
    public record Limits(long maxFileSizeBytes, int maxChunkSize, int maxFilenameBytes, int maxActivePerUser,
                         int maxActiveTotal, long windowBytes, int maxWindowChunks, long admissionTimeoutMs,
                         long offerTimeoutMs, long idleTimeoutMs, long tombstoneMs, int maxTombstones) {
        public Limits {
            if (maxFileSizeBytes < 0 || maxChunkSize < 1 || maxFilenameBytes < 1 || maxActivePerUser < 1
                    || maxActiveTotal < 1 || windowBytes < 1 || maxWindowChunks < 1 || admissionTimeoutMs < 1
                    || offerTimeoutMs < 1
                    || idleTimeoutMs < 1 || tombstoneMs < 0 || maxTombstones < 0) {
                throw new IllegalArgumentException("invalid file relay limits");
            }
        }

        /** Chunks held in the relay window for a given chunk size. */
        public int windowChunks(int chunkSize) {
            return (int) Math.max(1, Math.min(maxWindowChunks, windowBytes / chunkSize));
        }
    }

    private final SessionManager sessions;
    private final OutboundSender out;
    private final ServerClock clock;
    private final Limits limits;
    private final Map<String, RelayTransfer> transfers = new ConcurrentHashMap<>();
    /** Serializes admission checks (counts) for new offers. */
    private final ReentrantLock admission = new ReentrantLock();

    public FileRelay(SessionManager sessions, OutboundSender out, ServerClock clock, Limits limits) {
        this.sessions = sessions;
        this.out = out;
        this.clock = clock;
        this.limits = limits;
    }

    public Optional<RelayTransfer> get(String transferId) {
        return Optional.ofNullable(transfers.get(transferId));
    }

    public int activeCount() {
        int n = 0;
        for (RelayTransfer t : transfers.values()) {
            n += t.state().terminal() ? 0 : 1;
        }
        return n;
    }

    // ------------------------------------------------------------------ offer

    public RouteResult onOffer(Session sender, FileOffer offer) {
        String id = offer.transferId();
        if (!Messages.validId(id)) {
            return rejectToSender(sender, id, ErrorCode.INVALID_REQUEST, "invalid transfer_id");
        }
        String problem = validateOffer(offer);
        if (problem != null) {
            return rejectToSender(sender, id, ErrorCode.INVALID_REQUEST, problem);
        }
        if (offer.recipientId().equals(sender.userId())) {
            return rejectToSender(sender, id, ErrorCode.INVALID_REQUEST, "cannot send a file to yourself");
        }
        Optional<Session> recipient = sessions.activeSessionForUser(offer.recipientId());
        if (recipient.isEmpty()) {
            return rejectToSender(sender, id, ErrorCode.PEER_OFFLINE, "recipient is offline");
        }
        Session r = recipient.get();
        RelayTransfer t;
        admission.lock();
        try {
            RelayTransfer existing = transfers.get(id);
            if (existing != null) {
                if (existing.senderSessionId.equals(sender.sessionId()) && !existing.state().terminal()
                        && existing.sizeBytes == offer.sizeBytes() && existing.sha256.equals(lower(offer.sha256()))) {
                    return RouteResult.ignored("duplicate FILE_OFFER");
                }
                return rejectToSender(sender, id, ErrorCode.INVALID_REQUEST, "transfer_id already used");
            }
            int total = 0;
            int mine = 0;
            for (RelayTransfer x : transfers.values()) {
                if (!x.state().terminal()) {
                    total++;
                    if (x.senderUserId.equals(sender.userId())) {
                        mine++;
                    }
                }
            }
            if (total >= limits.maxActiveTotal() || mine >= limits.maxActivePerUser()) {
                return rejectToSender(sender, id, ErrorCode.BACKPRESSURE, "too many active transfers");
            }
            t = new RelayTransfer(id, sender.sessionId(), sender.userId(), r.sessionId(), r.userId(),
                    offer.filename(), offer.sizeBytes(), offer.chunkSize(), lower(offer.sha256()),
                    limits.windowChunks(offer.chunkSize()), clock.nanoTime());
            transfers.put(id, t);
        } finally {
            admission.unlock();
        }
        FileOfferNotice notice = new FileOfferNotice(id, sender.userId(), offer.filename(), offer.sizeBytes(),
                offer.chunkSize(), t.sha256);
        if (!out.trySend(r, StreamKey.file(id), notice)) {
            t.terminate(State.FAILED, clock.nanoTime());
            return rejectToSender(sender, id, ErrorCode.BACKPRESSURE, "recipient is not keeping up");
        }
        LOG.log(System.Logger.Level.INFO, "transfer {0}: {1} -> {2}, {3} bytes", id, sender.userId(), r.userId(),
                offer.sizeBytes());
        return RouteResult.ok();
    }

    private String validateOffer(FileOffer o) {
        if (o.recipientId() == null || o.recipientId().isEmpty() || o.recipientId().length() > 64) {
            return "invalid recipient_id";
        }
        String name = o.filename();
        if (name == null || name.isEmpty() || name.getBytes(StandardCharsets.UTF_8).length > limits.maxFilenameBytes()
                || name.codePoints().anyMatch(Character::isISOControl)) {
            return "invalid filename";
        }
        if (o.sizeBytes() < 0 || o.sizeBytes() > limits.maxFileSizeBytes()) {
            return "size_bytes out of range (max " + limits.maxFileSizeBytes() + ")";
        }
        if (o.chunkSize() < 1 || o.chunkSize() > limits.maxChunkSize()) {
            return "chunk_size out of range (max " + limits.maxChunkSize() + ")";
        }
        if (o.sha256() == null || !Messages.SHA256_HEX.matcher(o.sha256()).matches()) {
            return "sha256 must be 64 hex characters";
        }
        return null;
    }

    // ------------------------------------------------------------------ recipient decisions

    public RouteResult onAccept(Session from, FileAccept msg) {
        RelayTransfer t = transfers.get(msg.transferId());
        if (t == null || !t.recipientSessionId.equals(from.sessionId())) {
            return unknown(from, msg.transferId());
        }
        if (!t.transition(State.ACCEPTED, clock.nanoTime(), State.OFFERED)) {
            return RouteResult.ignored("accept in state " + t.state());
        }
        toSender(t, new FileAccept(t.transferId));
        return RouteResult.ok();
    }

    public RouteResult onReject(Session from, FileReject msg) {
        RelayTransfer t = transfers.get(msg.transferId());
        if (t == null || !t.recipientSessionId.equals(from.sessionId())) {
            return unknown(from, msg.transferId());
        }
        if (!t.transition(State.REJECTED, clock.nanoTime(), State.OFFERED)) {
            return RouteResult.ignored("reject in state " + t.state());
        }
        out.finishStream(from, StreamKey.file(t.transferId));
        toSender(t, new FileReject(t.transferId, sanitizeReason(msg.reason(), ErrorCode.FILE_REJECTED.name())));
        return RouteResult.ok();
    }

    // ------------------------------------------------------------------ data

    /**
     * Forwards one chunk. Blocks the calling (sender file-stream lane) thread while the relay
     * window is full, up to {@code admissionTimeoutMs}.
     */
    public RouteResult onChunk(Session from, FileChunk chunk) {
        RelayTransfer t = transfers.get(chunk.transferId());
        if (t == null || !t.senderSessionId.equals(from.sessionId())) {
            return unknown(from, chunk.transferId());
        }
        State s = t.state();
        if (s.terminal()) {
            return RouteResult.ignored("chunk for ended transfer");
        }
        if (s != State.ACCEPTED && s != State.TRANSFERRING) {
            return fail(t, ErrorCode.PROTOCOL_ERROR, "chunk in state " + s);
        }
        String problem = validateChunk(t, chunk);
        if (problem != null) {
            return fail(t, ErrorCode.PROTOCOL_ERROR, problem);
        }
        t.transition(State.TRANSFERRING, clock.nanoTime(), State.ACCEPTED);
        boolean acquired;
        try {
            acquired = t.window.tryAcquire(limits.admissionTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(t, ErrorCode.CANCELLED, "server shutting down");
        }
        if (!acquired) {
            return fail(t, ErrorCode.BACKPRESSURE, "recipient did not drain the relay window in time");
        }
        if (t.state().terminal()) {
            t.window.release();
            return RouteResult.ignored("transfer ended while waiting for window");
        }
        Optional<Session> recipient = sessions.get(t.recipientSessionId);
        if (recipient.isEmpty()) {
            t.window.release();
            return fail(t, ErrorCode.PEER_OFFLINE, "recipient went offline");
        }
        t.recordChunk(chunk.data().length, clock.nanoTime());
        out.sendUnchecked(recipient.get(), StreamKey.file(t.transferId), chunk).whenComplete((ok, err) -> {
            t.window.release();
            if (err != null) {
                fail(t, ErrorCode.IO_ERROR, "relay to recipient failed: " + err);
            }
        });
        return RouteResult.ok();
    }

    private static String validateChunk(RelayTransfer t, FileChunk c) {
        int len = c.data().length;
        if (t.sizeBytes == 0) {
            return "zero-byte transfer has no chunks";
        }
        if (c.chunkIndex() < 0 || c.offset() < 0 || len == 0 || len > t.chunkSize) {
            return "chunk index/offset/length out of range";
        }
        long chunks = (t.sizeBytes + t.chunkSize - 1) / t.chunkSize;
        if (c.chunkIndex() >= chunks || c.offset() != c.chunkIndex() * t.chunkSize) {
            return "offset does not match chunk_index * chunk_size";
        }
        long end = c.offset() + len;
        if (end > t.sizeBytes || (end < t.sizeBytes && len != t.chunkSize)) {
            return "chunk length inconsistent with size_bytes";
        }
        return null;
    }

    public RouteResult onFinish(Session from, FileFinish msg) {
        RelayTransfer t = transfers.get(msg.transferId());
        if (t == null || !t.senderSessionId.equals(from.sessionId())) {
            return unknown(from, msg.transferId());
        }
        if (!t.transition(State.FINISHED, clock.nanoTime(), State.ACCEPTED, State.TRANSFERRING)) {
            return t.state() == State.OFFERED ? fail(t, ErrorCode.PROTOCOL_ERROR, "finish before accept")
                    : RouteResult.ignored("finish in state " + t.state());
        }
        toRecipient(t, new FileFinish(t.transferId));
        return RouteResult.ok();
    }

    public RouteResult onComplete(Session from, FileComplete msg) {
        RelayTransfer t = transfers.get(msg.transferId());
        if (t == null || !t.recipientSessionId.equals(from.sessionId())) {
            return unknown(from, msg.transferId());
        }
        if (t.state() != State.FINISHED) {
            return t.state().terminal() ? RouteResult.ignored("complete in state " + t.state())
                    : fail(t, ErrorCode.PROTOCOL_ERROR, "complete before finish");
        }
        if (msg.verifiedSha256() == null || !t.sha256.equals(lower(msg.verifiedSha256()))) {
            return fail(t, ErrorCode.HASH_MISMATCH, "verified hash differs from offered hash");
        }
        if (!t.transition(State.COMPLETED, clock.nanoTime(), State.FINISHED)) {
            return RouteResult.ignored("complete race");
        }
        out.finishStream(from, StreamKey.file(t.transferId));
        toSender(t, new FileComplete(t.transferId, t.sha256));
        LOG.log(System.Logger.Level.INFO, "transfer {0} completed ({1} bytes relayed)", t.transferId,
                t.relayedBytes());
        return RouteResult.ok();
    }

    public RouteResult onCancel(Session from, FileCancel msg) {
        RelayTransfer t = transfers.get(msg.transferId());
        if (t == null || !t.involves(from.sessionId())) {
            return unknown(from, msg.transferId());
        }
        if (!t.terminate(State.CANCELLED, clock.nanoTime())) {
            return RouteResult.ignored("cancel in state " + t.state());
        }
        out.finishStream(from, StreamKey.file(t.transferId));
        FileCancel forward = new FileCancel(t.transferId, sanitizeReason(msg.reason(), ErrorCode.CANCELLED.name()));
        if (t.senderSessionId.equals(from.sessionId())) {
            toRecipient(t, forward);
        } else {
            toSender(t, forward);
        }
        return RouteResult.ok();
    }

    // ------------------------------------------------------------------ lifecycle

    /** Fails stale offers/transfers and evicts old tombstones. Called periodically. */
    public void sweep() {
        long now = clock.nanoTime();
        long offerTimeout = TimeUnit.MILLISECONDS.toNanos(limits.offerTimeoutMs());
        long idleTimeout = TimeUnit.MILLISECONDS.toNanos(limits.idleTimeoutMs());
        long tombstone = TimeUnit.MILLISECONDS.toNanos(limits.tombstoneMs());
        List<RelayTransfer> ended = new ArrayList<>();
        for (RelayTransfer t : List.copyOf(transfers.values())) {
            State s = t.state();
            if (s.terminal()) {
                if (now - t.endedNanos() > tombstone) {
                    transfers.remove(t.transferId, t);
                } else {
                    ended.add(t);
                }
            } else if (s == State.OFFERED && now - t.createdNanos > offerTimeout) {
                fail(t, ErrorCode.TIMEOUT, "offer was not answered in time");
            } else if (s != State.OFFERED && now - t.lastActivityNanos() > idleTimeout) {
                fail(t, ErrorCode.TIMEOUT, "transfer idle for too long");
            }
        }
        if (ended.size() > limits.maxTombstones()) {
            ended.sort(Comparator.comparingLong(RelayTransfer::endedNanos));
            for (int i = 0; i < ended.size() - limits.maxTombstones(); i++) {
                transfers.remove(ended.get(i).transferId, ended.get(i));
            }
        }
    }

    @Override
    public void onSessionEnded(Session session, EndReason reason) {
        for (RelayTransfer t : List.copyOf(transfers.values())) {
            if (t.involves(session.sessionId()) && !t.state().terminal()) {
                fail(t, ErrorCode.PEER_OFFLINE, "participant session ended: " + reason);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private RouteResult fail(RelayTransfer t, ErrorCode code, String detail) {
        if (!t.terminate(State.FAILED, clock.nanoTime())) {
            return RouteResult.ignored("already ended");
        }
        LOG.log(System.Logger.Level.WARNING, "transfer {0} failed: {1} ({2})", t.transferId, code, detail);
        FileCancel cancel = new FileCancel(t.transferId, code.name());
        toSender(t, cancel);
        toRecipient(t, cancel);
        return RouteResult.rejected(code, detail);
    }

    private RouteResult rejectToSender(Session sender, String transferId, ErrorCode code, String detail) {
        LOG.log(System.Logger.Level.INFO, "offer {0} from {1} rejected: {2} ({3})", transferId, sender.userId(),
                code, detail);
        if (Messages.validId(transferId)) {
            out.sendUnchecked(sender, StreamKey.file(transferId), new FileReject(transferId, code.name()));
        } else {
            out.trySend(sender, StreamKey.control(), new Messages.ErrorNotice(code, detail, false, null));
        }
        return RouteResult.rejected(code, detail);
    }

    private RouteResult unknown(Session from, String transferId) {
        out.trySend(from, StreamKey.control(), new Messages.ErrorNotice(ErrorCode.INVALID_REQUEST,
                "unknown transfer or not a participant", false, Messages.validId(transferId) ? transferId : null));
        return RouteResult.rejected(ErrorCode.INVALID_REQUEST, "unknown transfer or not a participant");
    }

    private void toSender(RelayTransfer t, Messages.Outbound m) {
        sessions.get(t.senderSessionId).ifPresent(s -> out.sendUnchecked(s, StreamKey.file(t.transferId), m));
    }

    private void toRecipient(RelayTransfer t, Messages.Outbound m) {
        sessions.get(t.recipientSessionId).ifPresent(s -> out.sendUnchecked(s, StreamKey.file(t.transferId), m));
    }

    private static String lower(String hex) {
        return hex.toLowerCase(java.util.Locale.ROOT);
    }

    private static String sanitizeReason(String reason, String fallback) {
        if (reason == null || reason.isBlank()) {
            return fallback;
        }
        String r = reason.codePoints().filter(c -> !Character.isISOControl(c))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return r.length() > 200 ? r.substring(0, 200) : r;
    }
}
