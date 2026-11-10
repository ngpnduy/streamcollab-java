package org.streamcollab.client.files;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.protocol.MessageCodec;
import org.streamcollab.shared.transport.ReliableTransport;

/** Session-scoped adapter; does not consume receive(). Bind inbound FILE streams in the dispatcher. */
public final class ReliableFilePort implements FilePort {
    private final ReliableTransport transport;
    private final String peer;
    private final Map<String, CompletionStage<Integer>> streams = new HashMap<>();
    private final Set<String> closed = new HashSet<>();
    private final Semaphore sends = new Semaphore(32);

    public ReliableFilePort(ReliableTransport transport, String peer) {
        this.transport = Objects.requireNonNull(transport);
        this.peer = Objects.requireNonNull(peer);
    }

    public synchronized void bind(String transferId, int stream) {
        if (closed.contains(transferId)) throw new FileFailure(FileFailure.Code.TRANSFER_CLOSED);
        streams.putIfAbsent(transferId, CompletableFuture.completedFuture(stream));
    }

    private synchronized CompletionStage<Integer> stream(String id) {
        if (closed.contains(id)) return CompletableFuture.failedFuture(new FileFailure(FileFailure.Code.TRANSFER_CLOSED));
        CompletionStage<Integer> current = streams.get(id);
        if (current == null) {
            try { current = transport.openStream(peer, ReliableTransport.StreamPurpose.FILE); }
            catch (RuntimeException error) { return CompletableFuture.failedFuture(FileFailure.from(error)); }
            streams.put(id, current);
        }
        return current;
    }

    @Override public CompletionStage<Void> control(String id, String recipient, AppMessage message) {
        try { return send(id, MessageCodec.encodeMessage(message)); }
        catch (RuntimeException error) { return CompletableFuture.failedFuture(FileFailure.from(error)); }
    }

    @Override public CompletionStage<Void> chunk(String id, byte[] bytes) { return send(id, bytes); }

    private CompletionStage<Void> send(String id, byte[] bytes) {
        if (!sends.tryAcquire()) return CompletableFuture.failedFuture(new FileFailure(FileFailure.Code.BACKPRESSURE));
        String messageId = UUID.randomUUID().toString();
        Instant deadline = Instant.now().plusSeconds(55);
        CompletionStage<Void> result;
        try {
            // Retained across BACKPRESSURE retries; callers cannot mutate the payload.
            byte[] owned = bytes.clone();
            result = stream(id).thenCompose(number -> attempt(id, number, messageId, owned, deadline));
        } catch (RuntimeException error) { result = CompletableFuture.failedFuture(FileFailure.from(error)); }
        return result.handle((ok, error) -> {
            sends.release();
            if (error != null) throw FileFailure.from(error);
            return (Void) null;
        });
    }

    private CompletionStage<Void> attempt(String transferId, int stream, String id, byte[] bytes, Instant deadline) {
        CompletionStage<ReliableTransport.SendReceipt> pending;
        synchronized (this) {
            if (closed.contains(transferId)) return CompletableFuture.failedFuture(new FileFailure(FileFailure.Code.TRANSFER_CLOSED));
            if (!Instant.now().isBefore(deadline)) return CompletableFuture.failedFuture(new FileFailure(FileFailure.Code.TIMEOUT));
            try { pending = transport.send(peer, stream, id, bytes, deadline); }
            catch (RuntimeException error) { pending = CompletableFuture.failedFuture(error); }
        }
        return pending.handle((receipt, error) -> {
            if (error == null) return CompletableFuture.<Void>completedFuture(null);
            FileFailure failure = FileFailure.from(error);
            if (failure.code() == FileFailure.Code.BACKPRESSURE && Instant.now().isBefore(deadline)) {
                return CompletableFuture.supplyAsync(() -> null, CompletableFuture.delayedExecutor(10, TimeUnit.MILLISECONDS))
                        .thenCompose(ignored -> attempt(transferId, stream, id, bytes, deadline));
            }
            return CompletableFuture.<Void>failedFuture(failure);
        }).thenCompose(stage -> stage);
    }

    @Override public void close(String id) {
        CompletionStage<Integer> stream;
        synchronized (this) {
            if (!closed.add(id)) return;
            stream = streams.remove(id);
        }
        if (stream != null) stream.thenCompose(number -> transport.closeStream(peer, number));
    }
}
