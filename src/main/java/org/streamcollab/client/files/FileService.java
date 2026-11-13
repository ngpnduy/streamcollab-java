package org.streamcollab.client.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.FileChunkCodec;
import org.streamcollab.shared.protocol.ProtocolLimits;
import static org.streamcollab.shared.models.AppMessage.MessageType.*;
import static org.streamcollab.client.files.TransferSnapshot.Direction.*;
import static org.streamcollab.client.files.TransferSnapshot.State.*;

/** Session-scoped file service. Incoming calls require authenticated server routing.
 * Each transfer serializes its disk/state work independently; no disk I/O or ACK wait
 * holds the service-wide admission lock. Dispatch incoming disk work off the peer loop.
 * Public asynchronous work is admitted before submission (32 outstanding tasks).
 */
public final class FileService implements AutoCloseable {
    public static final int CHUNK_SIZE = 32 * 1024;
    private static final long QUOTA = 1024L * 1024 * 1024;
    private final String user;
    private final SessionStorage storage;
    private final FilePort port;
    private final LongSupplier clock;
    private final Object admission = new Object();
    private final Map<String, Transfer> transfers = new ConcurrentHashMap<>();
    private final ArrayDeque<TransferSnapshot> events = new ArrayDeque<>();
    private final BoundedFileTasks workers = new BoundedFileTasks(32);
    private final BoundedFileTasks notifications = new BoundedFileTasks(5);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final AtomicLong reserved = new AtomicLong();
    private volatile boolean closed;

    private static final class Transfer {
        String id, sender, recipient, filename, hash;
        FileFailure.Code error;
        long size, progress, touched;
        int chunkSize;
        boolean sending, started, finishSent, reservationReleased;
        volatile TransferSnapshot.State state = OFFERED;
        Path path;
        InputStream input;
    }

    public FileService(String user, Path root, FilePort port) throws IOException {
        this(user, root, port, System::nanoTime);
    }

    public FileService(String user, Path root, FilePort port, LongSupplier clock) throws IOException {
        this.user = Objects.requireNonNull(user);
        this.port = Objects.requireNonNull(port);
        this.clock = Objects.requireNonNull(clock);
        storage = new SessionStorage(root);
        timer.scheduleAtFixedRate(this::expire, 1, 1, TimeUnit.SECONDS);
    }

    private static String hash(Path path) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException error) { throw new AssertionError(error); }
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[CHUNK_SIZE];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static void validateFilename(String name) {
        if (name == null || name.isEmpty() || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
                || name.getBytes(StandardCharsets.UTF_8).length > ProtocolLimits.MAX_FILENAME_LENGTH
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new FileFailure(FileFailure.Code.INVALID_FILENAME);
        }
    }

    /** Caller holds admission; no filesystem access in this critical section. */
    private void admit(Transfer t) {
        if (closed) throw new FileFailure(FileFailure.Code.SESSION_EXPIRED);
        if (t.size < 0 || t.size > ProtocolLimits.MAX_FILE_SIZE_BYTES) throw new FileFailure(FileFailure.Code.FILE_TOO_LARGE);
        if (transfers.size() >= 500 || transfers.values().stream().filter(x -> !x.state.terminal()).count() >= 5
                || t.size > QUOTA - reserved.get()) throw new FileFailure(FileFailure.Code.BACKPRESSURE);
        t.path = storage.directory.resolve(t.id + ".part");
        t.touched = clock.getAsLong();
        reserved.addAndGet(t.size);
        transfers.put(t.id, t);
    }

    public CompletionStage<String> offer(String recipient, Path source) {
        return offer(recipient, source, source == null ? null : source.getFileName().toString());
    }

    public CompletionStage<String> offer(String recipient, Path source, String filename) {
        return workers.submit(() -> {
            if (recipient == null || recipient.isBlank() || recipient.length() > 64 || recipient.equals(user) || source == null)
                throw new FileFailure(FileFailure.Code.INVALID_REQUEST);
            Transfer t = new Transfer();
            t.id = UUID.randomUUID().toString();
            t.sender = user;
            t.recipient = recipient;
            t.filename = filename;
            validateFilename(t.filename);
            t.size = Files.size(source);
            t.chunkSize = CHUNK_SIZE;
            t.sending = true;
            synchronized (admission) { admit(t); }
            try {
                synchronized (t) {
                    if (closed || t.state.terminal()) throw new FileFailure(FileFailure.Code.SESSION_EXPIRED);
                    // A stable snapshot is staged before advertising size/hash.
                    try (InputStream in = Files.newInputStream(source); OutputStream out = Files.newOutputStream(t.path)) {
                        byte[] buffer = new byte[CHUNK_SIZE];
                        long copied = 0;
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            copied += n;
                            if (copied > t.size) throw new IOException("Source changed during staging");
                            out.write(buffer, 0, n);
                        }
                        if (copied != t.size) throw new IOException("Source changed during staging");
                    }
                    t.hash = hash(t.path);
                    touch(t);
                }
                send(t, FILE_OFFER, new FileOfferBody(t.id, t.filename, t.size, t.chunkSize, t.hash));
                return t.id;
            } catch (Exception error) {
                synchronized (t) { end(t, FAILED, FileFailure.from(error).code(), true); }
                throw error;
            }
        });
    }

    public void incomingOffer(String sender, FileOfferBody offer) throws IOException {
        if (offer == null || sender == null || sender.isBlank()) throw new FileFailure(FileFailure.Code.INVALID_REQUEST);
        validateFilename(offer.filename());
        if (offer.transferId() == null || !offer.transferId().matches("[A-Za-z0-9_.-]{1,64}")
                || offer.chunkSize() < 1 || offer.chunkSize() > ProtocolLimits.MAX_FILE_CHUNK_SIZE
                || offer.sha256() == null || !offer.sha256().matches("[0-9a-fA-F]{64}"))
            throw new FileFailure(FileFailure.Code.INVALID_REQUEST);
        Transfer t = new Transfer();
        t.id = offer.transferId(); t.sender = sender; t.recipient = user;
        t.filename = offer.filename(); t.size = offer.sizeBytes(); t.chunkSize = offer.chunkSize();
        t.hash = offer.sha256().toLowerCase(Locale.ROOT);
        synchronized (admission) {
            if (closed) throw new FileFailure(FileFailure.Code.SESSION_EXPIRED);
            Transfer existing = transfers.get(t.id);
            if (existing != null) {
                if (existing.sending || !existing.sender.equals(sender) || existing.size != t.size
                        || existing.chunkSize != t.chunkSize || !existing.filename.equals(t.filename) || !existing.hash.equals(t.hash))
                    throw new FileFailure(FileFailure.Code.PROTOCOL_ERROR);
                return;
            }
            admit(t);
        }
        synchronized (t) {
            try {
                if (closed || t.state.terminal()) throw new FileFailure(FileFailure.Code.SESSION_EXPIRED);
                Files.createFile(t.path);
                publish(t);
            } catch (Exception error) {
                end(t, FAILED, FileFailure.from(error).code(), true);
                throw FileFailure.from(error);
            }
        }
    }

    public CompletionStage<Void> accept(String id) {
        return workers.submit(() -> {
            Transfer t = require(id);
            synchronized (t) {
                if (t.state.terminal() || (!t.sending && t.state != OFFERED)) return null;
                if (t.sending) throw new FileFailure(FileFailure.Code.INVALID_STATE);
                t.state = ACCEPTED;
                touch(t);
            }
            send(t, FILE_ACCEPT, new FileAcceptBody(id));
            return null;
        });
    }

    public CompletionStage<Void> reject(String id, String reason) { return terminate(id, true, reason); }
    public CompletionStage<Void> cancel(String id) { return terminate(id, false, "CANCELLED"); }

    private CompletionStage<Void> terminate(String id, boolean reject, String reason) {
        return workers.submit(() -> {
            Transfer t = require(id);
            synchronized (t) {
                if (t.state.terminal()) return null;
                if (reject && (t.sending || t.state != OFFERED)) throw new FileFailure(FileFailure.Code.INVALID_STATE);
                end(t, reject ? REJECTED : CANCELLED, reject ? FileFailure.Code.FILE_REJECTED : FileFailure.Code.CANCELLED, false);
            }
            try {
                send(t, reject ? FILE_REJECT : FILE_CANCEL, reject
                        ? new FileRejectBody(id, sanitizeReason(reason, "FILE_REJECTED")) : new FileCancelBody(id, "CANCELLED"));
            } finally { port.close(id); }
            return null;
        });
    }

    private static String sanitizeReason(String reason, String fallback) {
        if (reason == null || reason.isBlank()) return fallback;
        String clean = reason.codePoints().filter(c -> !Character.isISOControl(c))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return clean.isBlank() ? fallback : clean.substring(0, Math.min(200, clean.length()));
    }

    /** The dispatcher must preserve incoming order; the ACCEPT future includes sender work. */
    public CompletionStage<Void> incomingControl(String id, AppMessage message) {
        return incomingControl(id, message, false);
    }

    /** Release the receive lane after applying ACCEPT, while the sender runs independently. */
    public CompletionStage<Void> dispatchControl(String id, AppMessage message) {
        return incomingControl(id, message, true);
    }

    private CompletionStage<Void> incomingControl(String id, AppMessage message, boolean detachSend) {
        return workers.submit(() -> {
            Transfer t = require(id);
            boolean transmit = false;
            boolean complete = false;
            synchronized (t) {
                if (t.state.terminal()) return null;
                switch (message.body()) {
                    case FileAcceptBody b -> {
                        checkControl(id, b.transferId(), message, FILE_ACCEPT);
                        if (!t.sending) throw new FileFailure(FileFailure.Code.PROTOCOL_ERROR);
                        if (t.started) return null;
                        t.started = true; t.state = ACCEPTED; touch(t); transmit = true;
                    }
                    case FileRejectBody b -> {
                        checkControl(id, b.transferId(), message, FILE_REJECT);
                        FileFailure.Code code = FileFailure.remoteCode(b.reason());
                        boolean failure = code != null && code != FileFailure.Code.FILE_REJECTED && code != FileFailure.Code.CANCELLED;
                        end(t, failure ? FAILED : REJECTED, failure ? code : FileFailure.Code.FILE_REJECTED, false);
                        port.close(id);
                    }
                    case FileCancelBody b -> {
                        checkControl(id, b.transferId(), message, FILE_CANCEL);
                        FileFailure.Code code = FileFailure.remoteCode(b.reason());
                        boolean failure = code != null && code != FileFailure.Code.CANCELLED;
                        end(t, failure ? FAILED : CANCELLED, failure ? code : FileFailure.Code.CANCELLED, false);
                        port.close(id);
                    }
                    case FileCompleteBody b -> {
                        checkControl(id, b.transferId(), message, FILE_COMPLETE);
                        if (!t.sending || !t.finishSent || !t.hash.equalsIgnoreCase(b.verifiedSha256())) {
                            end(t, FAILED, FileFailure.Code.PROTOCOL_ERROR, true);
                            return null;
                        }
                        end(t, COMPLETED, null, false);
                        port.close(id);
                    }
                    case FileFinishBody b -> {
                        checkControl(id, b.transferId(), message, FILE_FINISH);
                        if (t.sending || (t.state != ACCEPTED && t.state != TRANSFERRING) || t.progress != t.size) {
                            end(t, FAILED, FileFailure.Code.SIZE_MISMATCH, true);
                            return null;
                        }
                        t.state = VERIFYING;
                        publish(t);
                        try {
                            if (!hash(t.path).equals(t.hash)) { end(t, FAILED, FileFailure.Code.CHECKSUM_MISMATCH, true); return null; }
                        } catch (IOException error) {
                            end(t, FAILED, FileFailure.Code.IO_ERROR, true);
                            throw error;
                        }
                        end(t, COMPLETED, null, false);
                        complete = true;
                    }
                    default -> throw new FileFailure(FileFailure.Code.PROTOCOL_ERROR);
                }
            }
            if (transmit && detachSend) {
                workers.submit(() -> { transmit(t); return null; }).whenComplete((ok, failure) -> {
                    if (failure != null) failTransfer(id, FileFailure.from(failure).code());
                });
            } else if (transmit) transmit(t);
            if (complete) {
                try { send(t, FILE_COMPLETE, new FileCompleteBody(id, t.hash)); }
                finally { port.close(id); }
            }
            return null;
        });
    }

    public void incomingChunk(byte[] encoded) throws IOException {
        FileChunkCodec.Chunk chunk;
        try { chunk = FileChunkCodec.decode(encoded); }
        catch (RuntimeException error) { throw new FileFailure(FileFailure.Code.PROTOCOL_ERROR, error); }
        var m = chunk.metadata();
        Transfer t = require(m.transferId());
        synchronized (t) {
            if (t.state.terminal()) return;
            byte[] data = chunk.data();
            if (t.sending || (t.state != ACCEPTED && t.state != TRANSFERRING) || m.offset() % t.chunkSize != 0
                    || m.chunkIndex() != m.offset() / t.chunkSize || m.offset() > t.size
                    || data.length != Math.min(t.chunkSize, t.size - m.offset()) || m.offset() > t.progress) {
                end(t, FAILED, FileFailure.Code.PROTOCOL_ERROR, true);
                return;
            }
            boolean conflict = false;
            try (RandomAccessFile file = new RandomAccessFile(t.path.toFile(), "rw")) {
                file.seek(m.offset());
                if (m.offset() < t.progress) {
                    byte[] prior = new byte[data.length];
                    file.readFully(prior);
                    conflict = !Arrays.equals(prior, data);
                } else {
                    file.write(data);
                    t.progress += data.length; t.state = TRANSFERRING; touch(t);
                }
            } catch (IOException error) {
                end(t, FAILED, FileFailure.Code.IO_ERROR, true);
                throw new FileFailure(FileFailure.Code.IO_ERROR, error);
            }
            // Close the disk handle before deleting a conflicting transfer (Windows too).
            if (conflict) end(t, FAILED, FileFailure.Code.PROTOCOL_ERROR, true);
        }
    }

    private void transmit(Transfer t) throws Exception {
        try {
            synchronized (t) {
                if (t.state.terminal()) return;
                t.input = Files.newInputStream(t.path);
            }
            try (InputStream in = t.input) {
                long offset = 0;
                while (offset < t.size) {
                    synchronized (t) { if (t.state.terminal()) return; t.state = TRANSFERRING; }
                    byte[] bytes = in.readNBytes((int) Math.min(t.chunkSize, t.size - offset));
                    if (bytes.length == 0) throw new IOException("Unexpected end of staged file");
                    await(port.chunk(t.id, FileChunkCodec.encode(new FileChunkBody(t.id, offset / t.chunkSize, offset), bytes)));
                    offset += bytes.length;
                    synchronized (t) { if (t.state.terminal()) return; t.progress = offset; touch(t); }
                }
                synchronized (t) { if (t.state.terminal()) return; t.finishSent = true; }
                send(t, FILE_FINISH, new FileFinishBody(t.id));
            }
        } catch (Exception error) {
            synchronized (t) { end(t, FAILED, FileFailure.from(error).code(), true); }
            throw error;
        }
    }

    private void send(Transfer t, AppMessage.MessageType type, AppMessage.MessageBody body) throws Exception {
        try {
            await(port.control(t.id, t.sending ? t.recipient : t.sender,
                    new AppMessage(type, null, body, type == FILE_OFFER ? t.recipient : null)));
        } catch (Exception error) {
            synchronized (t) { end(t, FAILED, FileFailure.from(error).code(), true); }
            throw error;
        }
    }

    private static void await(CompletionStage<Void> work) throws Exception {
        work.toCompletableFuture().get(60, TimeUnit.SECONDS);
    }

    private static void checkControl(String expected, String actual, AppMessage message, AppMessage.MessageType type) {
        if (!expected.equals(actual) || message.type() != type) throw new FileFailure(FileFailure.Code.PROTOCOL_ERROR);
    }

    private Transfer require(String id) {
        Transfer t = id == null ? null : transfers.get(id);
        if (t == null) throw new FileFailure(FileFailure.Code.UNKNOWN_TRANSFER);
        return t;
    }

    private void touch(Transfer t) { t.touched = clock.getAsLong(); publish(t); }

    private static TransferSnapshot view(Transfer t) {
        return new TransferSnapshot(t.id, t.sending ? SEND : RECEIVE, t.sender, t.recipient, t.filename,
                t.size, t.progress, t.hash, t.state, t.error == null ? null : t.error.name(), !t.sending && t.state == COMPLETED);
    }

    /** Called with the transfer lock; never acquire a transfer lock while holding events. */
    private void publish(Transfer t) {
        synchronized (events) {
            if (events.size() == 500) {
                // Keep at least the newest snapshot for each transfer on a slow poll.
                var seen = new java.util.HashSet<String>();
                var newestFirst = events.descendingIterator();
                while (newestFirst.hasNext()) {
                    var snapshot = newestFirst.next();
                    if (snapshot.transferId().equals(t.id) || !seen.add(snapshot.transferId())) {
                        newestFirst.remove();
                        break;
                    }
                }
            }
            events.addLast(view(t));
        }
    }

    public List<TransferSnapshot> drainEvents() {
        synchronized (events) { var result = List.copyOf(events); events.clear(); return result; }
    }

    public List<TransferSnapshot> snapshots() { return transfers.keySet().stream().map(this::snapshot).toList(); }

    /** Caller holds t, so cleanup and terminal transitions are serialized for this file only. */
    private void end(Transfer t, TransferSnapshot.State state, FileFailure.Code error, boolean notifyPeer) {
        if (t.state.terminal()) return;
        t.state = state; t.error = error;
        if (t.input != null) {
            try { t.input.close(); }
            catch (IOException failure) { t.error = FileFailure.Code.CLEANUP_FAILED; }
        }
        if (state != COMPLETED || t.sending) {
            try {
                Files.deleteIfExists(t.path);
                if (!t.reservationReleased) { reserved.addAndGet(-t.size); t.reservationReleased = true; }
            } catch (IOException failure) { t.error = FileFailure.Code.CLEANUP_FAILED; }
        }
        publish(t);
        if (notifyPeer && !closed) {
            notifications.submit(() -> {
                try { send(t, FILE_CANCEL, new FileCancelBody(t.id, error.name())); }
                finally { port.close(t.id); }
                return null;
            }).whenComplete((unused, failure) -> {
                if (failure != null) port.close(t.id); // Includes notification admission rejection.
            });
        }
    }

    public TransferSnapshot snapshot(String id) {
        Transfer t = require(id);
        synchronized (t) { return view(t); }
    }

    public Path download(String id) {
        Transfer t = require(id);
        synchronized (t) {
            if (t.sending || t.state != COMPLETED) throw new FileFailure(FileFailure.Code.NOT_READY);
            return t.path;
        }
    }

    public void failTransfer(String id, FileFailure.Code code) {
        Transfer t = transfers.get(id);
        if (t != null) synchronized (t) {
            end(t, FAILED, code, false);
            port.close(id);
        }
    }

    Path uploadDirectory() { return storage.directory; }

    public void expire() {
        long now = clock.getAsLong();
        for (Transfer t : transfers.values()) synchronized (t) {
            if (!t.state.terminal() && now - t.touched >= Duration.ofSeconds(t.state == OFFERED ? 120 : 60).toNanos())
                end(t, FAILED, FileFailure.Code.TIMEOUT, true);
        }
    }

    @Override public void close() {
        synchronized (admission) { if (closed) return; closed = true; }
        timer.shutdownNow(); workers.close(); notifications.close();
        for (Transfer t : transfers.values()) synchronized (t) {
            end(t, FAILED, FileFailure.Code.SESSION_EXPIRED, false);
            port.close(t.id);
        }
        try { storage.close(); }
        catch (IOException error) { throw new FileFailure(FileFailure.Code.CLEANUP_FAILED, error); }
    }
}
