package org.streamcollab.integration;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.streamcollab.server.app.TransportAdapter;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.BindResult;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.Session;

/**
 * In-memory stand-in for the shared reliable UDP transport (test tree only). It delivers typed
 * messages directly, so server routing/session logic can be integration-tested with the real
 * TLS control server before Member 1's transport is merged. It provides no reliability or
 * encryption and is not a second transport implementation.
 */
final class ServerFakeTransport implements TransportAdapter {
    record Received(StreamKey stream, Messages.Outbound message) {
    }

    /** One simulated client agent endpoint. */
    final class Peer {
        final String sessionId;
        final InetSocketAddress endpoint;
        final List<Received> log = new ArrayList<>();

        Peer(String sessionId, InetSocketAddress endpoint) {
            this.sessionId = sessionId;
            this.endpoint = endpoint;
        }

        BindResult bind(String nonce, String proof) {
            return handler.onBind(sessionId, endpoint, nonce, proof);
        }

        CompletionStage<Void> send(String streamId, Messages.Inbound m) {
            return handler.onMessage(sessionId, endpoint, streamId, m);
        }

        /** Sends as another session ID from this peer's endpoint (spoofing attempt). */
        CompletionStage<Void> sendAs(String otherSessionId, String streamId, Messages.Inbound m) {
            return handler.onMessage(otherSessionId, endpoint, streamId, m);
        }

        /** Waits until some received message (from the whole history) matches {@code p}. */
        <T extends Messages.Outbound> T await(Class<T> type, Predicate<T> p, long timeoutMs)
                throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                for (Received r : history()) {
                    if (type.isInstance(r.message()) && p.test(type.cast(r.message()))) {
                        return type.cast(r.message());
                    }
                }
                if (System.currentTimeMillis() > deadline) {
                    return null;
                }
                Thread.sleep(5);
            }
        }

        <T extends Messages.Outbound> long count(Class<T> type, Predicate<T> p) {
            return history().stream().filter(r -> type.isInstance(r.message()) && p.test(type.cast(r.message())))
                    .count();
        }

        List<Received> history() {
            synchronized (log) {
                return List.copyOf(log);
            }
        }
    }

    private volatile InboundHandler handler;
    final Map<String, Peer> peers = new ConcurrentHashMap<>();
    final Map<String, Boolean> keysInstalled = new ConcurrentHashMap<>();
    final Map<String, EndReason> closed = new ConcurrentHashMap<>();

    Peer peer(String sessionId, int port) {
        return peers.computeIfAbsent(sessionId, id -> new Peer(id, new InetSocketAddress("127.0.0.1", port)));
    }

    @Override
    public void start(InboundHandler h) {
        this.handler = h;
    }

    @Override
    public CompletionStage<Void> send(Session target, StreamKey stream, Messages.Outbound message) {
        Peer p = peers.get(target.sessionId());
        if (p == null || !p.endpoint.equals(target.udpEndpoint())) {
            return CompletableFuture.failedFuture(new IllegalStateException("no peer at bound endpoint"));
        }
        synchronized (p.log) {
            p.log.add(new Received(stream, message));
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void installSessionKeys(Session session, byte[] keyMaterial) {
        if (keyMaterial.length != 32) {
            throw new IllegalArgumentException("expected 32 bytes of key material");
        }
        keysInstalled.put(session.sessionId(), true);
    }

    @Override
    public void closeSession(Session session, EndReason reason) {
        closed.put(session.sessionId(), reason);
        keysInstalled.remove(session.sessionId());
    }

    @Override
    public void close() {
    }
}
