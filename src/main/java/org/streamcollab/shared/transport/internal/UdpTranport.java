package org.streamcollab.shared.transport.internal;

import org.streamcollab.shared.transport.ReliableTransport;
import org.streamcollab.shared.transport.TransportEvent;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

public class UdpTranport implements ReliableTransport {
    private static final int PEER_COMMAND_CAPACITY = 1024;

    private final ConcurrentHashMap<String, PeerLoop> peerLoops = new ConcurrentHashMap<>();

    @Override 
    public CompletionStage<Integer> openStream(String peerId, StreamPurpose purpose) {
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

    @Override
    public CompletionStage<TransportEvent> receive() {
        return CompletableFuture.completedFuture(null);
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

    private PeerLoop createNewPeerLoop(String id) {
        PeerLoop loop = new PeerLoop(id, PEER_COMMAND_CAPACITY);

        Thread.ofVirtual()
            .name("peer-loop-" + id)
            .start(loop::run);

        return loop;
    }
}
