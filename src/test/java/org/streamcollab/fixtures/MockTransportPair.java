package org.streamcollab.fixtures;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.concurrent.*;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolException.ErrorCode;
import org.streamcollab.shared.transport.*;

/** Two in-memory peers for application tests. The caller controls when events are consumed. */
public final class MockTransportPair {
    private final HashMap<Integer, ReliableTransport.StreamPurpose> purposes = new HashMap<>();
    private final Endpoint client;
    private final Endpoint server;
    private boolean closed;

    public MockTransportPair(String clientId, String serverId) {
        client = new Endpoint(clientId, 3);
        server = new Endpoint(serverId, 2);
        client.remote = server;
        server.remote = client;
    }

    public ReliableTransport client() { return client; }
    public ReliableTransport server() { return server; }

    private final class Endpoint implements ReliableTransport {
        final String id;
        final ArrayDeque<TransportEvent> events = new ArrayDeque<>();
        CompletableFuture<TransportEvent> waiter;
        Endpoint remote;
        int next;

        Endpoint(String id, int next) { this.id = id; this.next = next; }

        public CompletionStage<Integer> openStream(String peer, StreamPurpose purpose) {
            synchronized (MockTransportPair.this) {
                if (closed || !remote.id.equals(peer)) return failure(ErrorCode.PEER_OFFLINE);
                int stream = next;
                next += 2;
                purposes.put(stream, purpose);
                return CompletableFuture.completedFuture(stream);
            }
        }

        public CompletionStage<SendReceipt> send(String peer, int stream, String message, byte[] payload, Instant deadline) {
            synchronized (MockTransportPair.this) {
                if (closed || !remote.id.equals(peer)) return failure(ErrorCode.PEER_OFFLINE);
                if (!purposes.containsKey(stream)) return failure(ErrorCode.INVALID_REQUEST);
                if (!Instant.now().isBefore(deadline)) return failure(ErrorCode.TIMEOUT);
                if (!remote.offer(new TransportEvent.MessageReceived(id, stream, message, payload, purposes.get(stream))))
                    return failure(ErrorCode.BACKPRESSURE);
                return CompletableFuture.completedFuture(new SendReceipt(message, DeliveryStatus.PEER_RECEIVED));
            }
        }

        boolean offer(TransportEvent event) {
            if (waiter != null) {
                var pending = waiter;
                waiter = null;
                pending.complete(event);
            } else {
                if (events.size() == 64) return false;
                events.addLast(event);
            }
            return true;
        }

        public CompletionStage<TransportEvent> receive() {
            synchronized (MockTransportPair.this) {
                if (closed) return failure(ErrorCode.CANCELLED);
                if (!events.isEmpty()) return CompletableFuture.completedFuture(events.removeFirst());
                if (waiter != null) return failure(ErrorCode.BACKPRESSURE);
                waiter = new CompletableFuture<>();
                return waiter.minimalCompletionStage();
            }
        }

        public CompletionStage<Void> closeStream(String peer, int stream) {
            synchronized (MockTransportPair.this) {
                if (!remote.id.equals(peer)) return failure(ErrorCode.PEER_OFFLINE);
                if (purposes.containsKey(stream)) {
                    if (remote.events.size() == 64) return failure(ErrorCode.BACKPRESSURE);
                    purposes.remove(stream);
                    remote.offer(new TransportEvent.StreamClosed(id, stream, "Remote stream closed"));
                }
                return CompletableFuture.completedFuture(null);
            }
        }

        public CompletionStage<Void> closePeer(String peer, String reason) {
            synchronized (MockTransportPair.this) {
                if (!remote.id.equals(peer)) return failure(ErrorCode.PEER_OFFLINE);
                closed = true;
                purposes.clear();
                for (var endpoint : java.util.List.of(client, server)) {
                    endpoint.events.clear();
                    if (endpoint.waiter != null) endpoint.waiter.completeExceptionally(
                        new ProtocolException(ErrorCode.CANCELLED, reason, false));
                }
                return CompletableFuture.completedFuture(null);
            }
        }
    }

    private static <T> CompletionStage<T> failure(ErrorCode code) {
        return CompletableFuture.failedFuture(new ProtocolException(code, code.name(), code == ErrorCode.BACKPRESSURE));
    }
}
