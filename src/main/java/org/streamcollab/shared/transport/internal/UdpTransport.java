package org.streamcollab.shared.transport.internal;

import org.streamcollab.shared.transport.TransportFeedback;
import org.streamcollab.shared.transport.ReliableTransport;
import org.streamcollab.shared.transport.TransportEvent;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

public class UdpTransport implements ReliableTransport, AutoCloseable {
    private final ReceiveEvents events = new ReceiveEvents(64);
    private boolean closed;
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private static final int PEER_COMMAND_CAPACITY = 1024;

    private final ConcurrentHashMap<String, PeerLoop> peerLoops = new ConcurrentHashMap<>();

    @Override 
    public synchronized CompletionStage<Integer> openStream(String peerId, StreamPurpose purpose) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Transport closed"));
        return peerLoops.computeIfAbsent(peerId, this::createNewPeerLoop)
                        .openStream(purpose);
    }

    @Override 
    public CompletionStage<SendReceipt> send(String peerId, int streamId, String messageId, byte[] payload, Instant deadline) {
        PeerLoop loop = peerLoops.get(peerId);
        if (loop == null) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Peer is not initialized.")
            );
        }

        CompletableFuture<SendReceipt> result = new CompletableFuture<>();
        loop.enqueueSend(streamId, messageId, payload, deadline, result);
        return result.minimalCompletionStage();
    }

    /** Install the single asynchronous server consumer before binding a peer. */
    public CompletionStage<Void> consumeStreams(
            java.util.function.Function<TransportEvent, CompletionStage<Void>> consumer) {
        return events.consumeStreams(consumer);
    }

    @Override
    public CompletionStage<TransportEvent> receive() {
        return events.receive();
    }

    @Override 
    public CompletionStage<Void> closeStream(
        String peerId,
        int streamId
    ) {
        PeerLoop loop = peerLoops.get(peerId);

        if (loop == null) {
            return CompletableFuture.completedFuture(null);
        }

        return loop.closeStream(streamId);
    }

    @Override 
    public CompletionStage<Void> closePeer(String peerId, String reason) {
        PeerLoop loop = peerLoops.get(peerId);

        if (loop == null) {
            return CompletableFuture.completedFuture(null);
        }

        return loop.shutdown().whenComplete((ignored, error) -> {
            peerLoops.remove(peerId, loop);
        });
    }

    /** Register a fresh verified session before opening application streams. */
    public synchronized CompletionStage<UdpReceiveWorker.Route> bindPeer(String peerId, int sessionId,
            boolean client, PeerDispatcher.PacketSealer sealer, UdpReceiveWorker.Opener opener,
            UdpSendWorker.Port outbound, TransportFeedback feedback) {
        if (closed || peerLoops.containsKey(peerId))
            return CompletableFuture.failedFuture(new IllegalStateException("Transport closed or peer already bound"));
        java.util.Objects.requireNonNull(opener);
        var loop = createNewPeerLoop(peerId);
        peerLoops.put(peerId, loop);
        loop.termination().whenComplete((ok, error) -> peerLoops.remove(peerId, loop));
        return loop.attach(sessionId, sealer, outbound, feedback, client)
            .thenApply(ignored -> new UdpReceiveWorker.Route(loop, opener))
            .whenComplete((route, error) -> {
                if (error != null) { loop.shutdown(); peerLoops.remove(peerId, loop); }
            });
    }

    // Called only when registering a verified session binding.
    public UdpReceiveWorker.Route existingRoute(String peerId, UdpReceiveWorker.Opener opener) {
        var loop = peerLoops.get(peerId);
        if (loop == null) throw new IllegalStateException("Unknown peer");
        return new UdpReceiveWorker.Route(loop, java.util.Objects.requireNonNull(opener));
    }

    /** Stop admission now; completes after every captured peer owner has cleaned up. */
    public synchronized CompletionStage<Void> shutdown() {
        if (closed) return stopped.minimalCompletionStage();
        closed = true;
        var owners = java.util.List.copyOf(peerLoops.values());
        var completions = owners.stream().map(loop -> loop.shutdown().toCompletableFuture())
            .toArray(CompletableFuture<?>[]::new);
        peerLoops.clear();
        events.close();
        CompletableFuture.allOf(completions).whenComplete((ok, error) -> {
            if (error == null) stopped.complete(null);
            else stopped.completeExceptionally(error);
        });
        return stopped.minimalCompletionStage();
    }

    @Override public void close() { shutdown(); }

    private PeerLoop createNewPeerLoop(String id) {
        PeerLoop loop = new PeerLoop(id, PEER_COMMAND_CAPACITY, events);

        Thread.ofVirtual()
            .name("peer-loop-" + id)
            .start(loop::run);

        return loop;
    }
}
