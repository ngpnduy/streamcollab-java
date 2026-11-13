package org.streamcollab.client.files;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.*;
import static org.streamcollab.client.files.FileFailure.Code.*;

/** Owns the HTTP staging and authenticated inbound stream mappings for one login. */
public final class AgentFiles implements AutoCloseable {
    private static final int MAX_UPLOADS = 5;
    private static final int MAX_REQUESTS = 500;
    private static final long UPLOAD_TTL = Duration.ofMinutes(10).toNanos();
    private final String user;
    private final ReliableFilePort port;
    private final FileService service;
    private final Map<String, Upload> uploads = new HashMap<>();
    private final Map<String, Offer> offers = new HashMap<>();
    private final Map<String, Integer> inbound = new HashMap<>();
    private final Map<Integer, String> streamOwners = new HashMap<>();
    private volatile boolean retired;

    private record Upload(Path path, long createdAt) {}
    private record Offer(String upload, String recipient, String filename, CompletionStage<String> result) {}
    public record Download(InputStream body, long length, String filename) implements AutoCloseable {
        @Override public void close() throws IOException { body.close(); }
    }

    public AgentFiles(String user, Path root, ReliableTransport transport, String peer) throws IOException {
        this.user = user;
        port = new ReliableFilePort(transport, peer);
        service = new FileService(user, root, port);
    }

    private void requireActive() {
        if (retired) throw new FileFailure(SESSION_EXPIRED);
    }

    public String upload(InputStream input, int length) throws IOException {
        if (length < 0 || length > ProtocolLimits.MAX_FILE_SIZE_BYTES) throw new FileFailure(FILE_TOO_LARGE);
        String id = UUID.randomUUID().toString();
        Upload upload;
        synchronized (this) {
            requireActive();
            expireUploads();
            if (uploads.size() >= MAX_UPLOADS) throw new FileFailure(BACKPRESSURE);
            upload = new Upload(Files.createTempFile(service.uploadDirectory(), "upload-", ".part"), 0);
            uploads.put(id, upload);
        }
        boolean ready = false;
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        try {
            try (var out = Files.newOutputStream(upload.path())) {
                byte[] bytes = new byte[32 * 1024];
                int remaining = length;
                while (remaining > 0) {
                    requireActive();
                    if (System.nanoTime() >= deadline) throw new FileFailure(TIMEOUT);
                    int n = input.read(bytes, 0, Math.min(remaining, bytes.length));
                    if (n < 0) throw new FileFailure(INVALID_REQUEST);
                    out.write(bytes, 0, n);
                    remaining -= n;
                }
            }
            synchronized (this) {
                requireActive();
                uploads.put(id, new Upload(upload.path(), System.nanoTime()));
                ready = true;
            }
            return id;
        } finally {
            if (!ready) removeUpload(id);
        }
    }

    public synchronized CompletionStage<String> offer(String request, String uploadId, String recipient, String filename) {
        requireActive();
        Offer previous = offers.get(request);
        if (previous != null) {
            if (!previous.upload().equals(uploadId) || !previous.recipient().equals(recipient)
                    || !previous.filename().equals(filename)) throw new FileFailure(INVALID_STATE);
            return previous.result();
        }
        FileService.validateFilename(filename);
        if (filename.contains("/") || filename.contains("\\") || filename.equals(".") || filename.equals("..")
                || !recipient.matches("[A-Za-z0-9_.-]{1,64}") || user.equals(recipient))
            throw new FileFailure(INVALID_REQUEST);
        expireUploads();
        var upload = uploads.get(uploadId);
        if (upload == null || upload.createdAt() == 0) throw new FileFailure(UNKNOWN_TRANSFER);
        if (offers.size() >= MAX_REQUESTS) throw new FileFailure(BACKPRESSURE);
        if (offers.values().stream().anyMatch(offer -> offer.upload().equals(uploadId))) throw new FileFailure(INVALID_STATE);
        var result = service.offer(recipient, upload.path(), filename);
        offers.put(request, new Offer(uploadId, recipient, filename, result));
        result.whenComplete((v, error) -> {
            synchronized (this) {
                if (error != null && FileFailure.from(error).retryable()) offers.remove(request);
                else removeUpload(uploadId);
            }
        });
        return result;
    }

    public CompletionStage<Void> action(String id, String action) {
        requireActive();
        var snapshot = service.snapshot(id);
        var state = snapshot.state();
        if (state.terminal()) {
            if ("cancel".equals(action) && state == TransferSnapshot.State.CANCELLED
                    || "reject".equals(action) && state == TransferSnapshot.State.REJECTED)
                return CompletableFuture.completedFuture(null);
            throw new FileFailure(INVALID_STATE);
        }
        return switch (action) {
            case "accept" -> service.accept(id);
            case "reject" -> service.reject(id, "FILE_REJECTED");
            case "cancel" -> service.cancel(id);
            default -> throw new FileFailure(INVALID_REQUEST);
        };
    }

    public Download download(String id) throws IOException {
        requireActive();
        var path = service.download(id);
        var snapshot = service.snapshot(id);
        return new Download(Files.newInputStream(path), snapshot.totalBytes(), snapshot.filename());
    }

    public List<TransferSnapshot> drainEvents() { return service.drainEvents(); }
    public TransferSnapshot snapshot(String id) { return service.snapshot(id); }

    public synchronized void expireUploads() {
        long now = System.nanoTime();
        var expired = uploads.entrySet().stream()
                .filter(e -> e.getValue().createdAt() != 0 && now - e.getValue().createdAt() >= UPLOAD_TTL
                        && offers.values().stream().noneMatch(offer -> offer.upload().equals(e.getKey())))
                .map(Map.Entry::getKey).toList();
        expired.forEach(this::removeUpload);
    }

    private synchronized void removeUpload(String id) {
        var upload = uploads.get(id);
        if (upload == null) return;
        try { Files.deleteIfExists(upload.path()); uploads.remove(id); }
        catch (IOException ignored) { /* SessionStorage retries cleanup on session close. */ }
    }

    public void receive(TransportEvent.MessageReceived event) throws IOException {
        requireActive();
        byte[] payload = event.payload();
        if (payload.length > 0 && payload[0] == 1) {
            String id = FileChunkCodec.decode(payload).metadata().transferId();
            if (!matches(id, event.streamId())) throw new FileFailure(PROTOCOL_ERROR);
            service.incomingChunk(payload);
            return;
        }
        var message = MessageCodec.decodeMessage(payload);
        if (message.body() instanceof FileOfferBody offer) {
            if (!user.equals(message.recipientId()) || offer.senderId() == null || user.equals(offer.senderId()))
                throw new FileFailure(PROTOCOL_ERROR);
            bindInbound(offer.transferId(), event.streamId());
            port.bind(offer.transferId(), event.streamId());
            try {
                service.incomingOffer(offer.senderId(), offer);
            } catch (FileFailure error) {
                // Respond on the incoming stream even if admission failed before a transfer existed.
                port.control(offer.transferId(), offer.senderId(), new AppMessage(AppMessage.MessageType.FILE_REJECT,
                        null, new FileRejectBody(offer.transferId(), error.code().name())))
                        .whenComplete((v, e) -> port.close(offer.transferId()));
            }
            return;
        }
        String id = switch (message.body()) {
            case FileAcceptBody b -> b.transferId();
            case FileRejectBody b -> b.transferId();
            case FileCancelBody b -> b.transferId();
            case FileCompleteBody b -> b.transferId();
            case FileFinishBody b -> b.transferId();
            default -> throw new FileFailure(PROTOCOL_ERROR);
        };
        var snapshot = service.snapshot(id);
        if (snapshot.direction() == TransferSnapshot.Direction.SEND) bindInbound(id, event.streamId());
        else if (!matches(id, event.streamId())) throw new FileFailure(PROTOCOL_ERROR);
        service.dispatchControl(id, message).toCompletableFuture().join();
    }

    private synchronized void bindInbound(String id, int stream) {
        Integer existing = inbound.get(id);
        String owner = streamOwners.get(stream);
        if (existing != null && existing != stream || owner != null && !owner.equals(id))
            throw new FileFailure(PROTOCOL_ERROR);
        if (existing == null && inbound.size() >= MAX_REQUESTS) throw new FileFailure(BACKPRESSURE);
        inbound.put(id, stream);
        streamOwners.put(stream, id);
    }

    private synchronized boolean matches(String id, int stream) {
        return Objects.equals(inbound.get(id), stream);
    }

    public void streamClosed(int stream) {
        String id;
        synchronized (this) { id = streamOwners.get(stream); }
        if (id != null) service.failTransfer(id, TRANSFER_CLOSED);
    }

    public void retire() { retired = true; }

    @Override public void close() {
        retire();
        service.close();
    }
}
