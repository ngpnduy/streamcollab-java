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
    private boolean closed;
    private boolean deliveryStarted;

    ReceiveEvents(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Invalid event capacity");
        this.capacity = capacity;
    }

    synchronized CompletionStage<TransportEvent> receive() {
        if (closed) return CompletableFuture.failedFuture(closedError());
        if (waiter != null) return CompletableFuture.failedFuture(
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
        return closed ? 0 : capacity - queue.size();
    }

    // Peer loops serialize admission to the shared queue before consuming reassembly state.
    synchronized boolean transfer(String peerId, StreamState stream) {
        if (closed || queue.size() >= capacity) return false;
        Optional<CompletedMessage> ready = stream.getReassembler().pollCompletedInOrder();
        if (ready.isEmpty()) return false;
        var message = ready.get();
        queue.addLast(new TransportEvent.MessageReceived(peerId, stream.getStreamId(),
            message.messageId(), message.payload(), stream.getPurpose()));
        notifyAll();
        return true;
    }

    synchronized boolean offer(TransportEvent event) {
        if (closed || queue.size() >= capacity) return false;
        queue.addLast(event);
        notifyAll();
        return true;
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
        if (target != null) target.completeExceptionally(closedError());
    }

    private static ProtocolException closedError() {
        return new ProtocolException(ErrorCode.CANCELLED, "Transport receiver closed", false);
    }
}
