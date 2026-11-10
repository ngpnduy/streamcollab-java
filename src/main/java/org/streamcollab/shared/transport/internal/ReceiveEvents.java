package org.streamcollab.shared.transport.internal;

import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.streamcollab.shared.transport.TransportEvent;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolException.ErrorCode;

/** Shared by the peer loops of one transport endpoint. */
final class ReceiveEvents implements AutoCloseable {
    private final ArrayDeque<TransportEvent> queue = new ArrayDeque<>();
    private final int capacity;
    private CompletableFuture<TransportEvent> waiter;
    private java.util.function.Function<TransportEvent, CompletionStage<Void>> consumer;
    private record Lane(String peer, int stream) {}
    private final java.util.Set<Lane> active = new java.util.HashSet<>();
    private final CompletableFuture<Void> consumerDone = new CompletableFuture<>();
    private boolean closed;
    private boolean deliveryStarted;

    ReceiveEvents(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Invalid event capacity");
        this.capacity = capacity;
    }

    synchronized CompletionStage<TransportEvent> receive() {
        if (closed) return CompletableFuture.failedFuture(closedError());
        if (consumer != null || waiter != null) return CompletableFuture.failedFuture(
            new ProtocolException(ErrorCode.BACKPRESSURE, "A receive is already pending", true));
        waiter = new CompletableFuture<>();
        if (!deliveryStarted) {
            deliveryStarted = true;
            Thread.ofVirtual().name("transport-event-delivery").start(this::deliver);
        }
        notifyAll();
        return waiter.minimalCompletionStage();
    }

    synchronized int freeSlots() {
        return closed ? 0 : capacity - queue.size() - active.size();
    }

    // Peer loops serialize admission to the shared queue before consuming reassembly state.
    synchronized boolean transfer(String peerId, StreamState stream) {
        if (freeSlots() == 0) return false;
        if (consumer != null) {
            var key = new Lane(peerId, stream.getStreamId());
            if (active.contains(key) || queue.stream().anyMatch(e -> lane(e).equals(key))) return false;
        }
        Optional<CompletedMessage> ready = stream.getReassembler().pollCompletedInOrder();
        if (ready.isEmpty()) return false;
        var message = ready.get();
        queue.addLast(new TransportEvent.MessageReceived(peerId, stream.getStreamId(),
            message.messageId(), message.payload(), stream.getPurpose()));
        notifyAll();
        return true;
    }

    synchronized boolean offer(TransportEvent event) {
        if (freeSlots() == 0) return false;
        queue.addLast(event);
        notifyAll();
        return true;
    }

    /** One downstream admission per stream; completion returns the held queue slot. */
    synchronized CompletionStage<Void> consumeStreams(
            java.util.function.Function<TransportEvent, CompletionStage<Void>> sink) {
        if (closed || deliveryStarted) throw new IllegalStateException("Receiver already in use");
        consumer = java.util.Objects.requireNonNull(sink);
        deliveryStarted = true;
        Thread.ofVirtual().name("transport-stream-delivery").start(this::deliverStreams);
        return consumerDone.minimalCompletionStage();
    }

    private static Lane lane(TransportEvent event) {
        return switch (event) {
            case TransportEvent.MessageReceived m -> new Lane(m.peerId(), m.streamId());
            case TransportEvent.StreamClosed c -> new Lane(c.peerId(), c.streamId());
            case TransportEvent.PeerTimedOut t -> new Lane(t.peerId(), 0);
        };
    }

    private void deliverStreams() {
        try {
            while (true) {
                TransportEvent event;
                synchronized (this) {
                    while (true) {
                        if (closed) return;
                        event = queue.stream().filter(e -> !active.contains(lane(e))).findFirst().orElse(null);
                        if (event != null) break;
                        wait();
                    }
                    queue.remove(event);
                    active.add(lane(event));
                }
                Lane key = lane(event);
                consumer.apply(event).whenComplete((v,error) -> {
                    if (error != null) consumerDone.completeExceptionally(error);
                    synchronized (this) {
                        active.remove(key);
                        notifyAll();
                    }
                });
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            consumerDone.completeExceptionally(e);
        } catch (RuntimeException e) { consumerDone.completeExceptionally(e); }
    }

    private void deliver() {
        try {
            for (;;) {
                CompletableFuture<TransportEvent> target;
                TransportEvent event;
                synchronized (this) {
                    while (!closed && (waiter == null || queue.isEmpty())) wait();
                    if (closed) return;
                    target = waiter;
                    waiter = null;
                    event = queue.removeFirst();
                }
                target.complete(event);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
        }
    }

    @Override public void close() {
        CompletableFuture<TransportEvent> target;
        synchronized (this) {
            closed = true;
            target = waiter;
            waiter = null;
            queue.clear();
            notifyAll();
        }
        consumerDone.complete(null);
        if (target != null) target.completeExceptionally(closedError());
    }

    private static ProtocolException closedError() {
        return new ProtocolException(ErrorCode.CANCELLED, "Transport receiver closed", false);
    }
}
