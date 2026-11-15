package org.streamcollab.shared.transport.internal;

import java.nio.ByteBuffer;
import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.transport.TransportEvent;
import org.streamcollab.shared.transport.TransportFeedback;
import java.util.function.IntSupplier;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolException.ErrorCode;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;

public class PeerLoop {
    private static final Duration MAX_SEND_WAIT = Duration.ofDays(1);
    private static final long POLL_TIMEOUT_MS = 20;
    private static final int MANAGEMENT = 1;
    private static final byte OPEN = 1, CLOSE = 2, RESET = 3;
    private long nextControlSequence;
    private long nextControlId;
    private boolean applyingClosure;
    private static final int MAX_RETRY_SCHEDULES = 10;
    private final PeerState state;
    private final LinkedBlockingQueue<Command> commandQueue;
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean accepting = true;
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();
    private PeerDispatcher dispatcher;
    private UdpSendWorker.Port outbound;
    private IntSupplier dataBudget;

    private final String peerId;
    private final ReceiveEvents events;

    public PeerLoop(String peerId, int capacity) {
        this(peerId, capacity, new ReceiveEvents(64));
    }

    PeerLoop(String peerId, int capacity, ReceiveEvents events) {
        this.peerId = peerId;
        this.events = events;
        Objects.requireNonNull(peerId, "peerId");

        if (capacity <= 0) {
            throw new IllegalArgumentException("Command queue capacity must be positive.");
        }

        this.state = new PeerState(peerId);
        this.commandQueue = new LinkedBlockingQueue<>(capacity);
    }

    private abstract static class Command {
        protected abstract void execute() throws Exception;

        abstract void fail(Throwable cause);

        final void run() {
            try {
                execute();
            } catch (Exception e) {
                fail(e);
            } catch (Error e) {
                fail(e);
                throw e;
            }
        }
    }

    private void submit(Command command) {
        ProtocolException rejection = null;

        synchronized (lifecycleLock) {
            if (!accepting) {
                rejection = closedError();
            }
            else if (!commandQueue.offer(command)) {
                rejection = new ProtocolException(ErrorCode.BACKPRESSURE, "Peer command queue is full.", true);
            }
        }

        if (rejection != null) {
            command.fail(rejection);
        }
    }

    public CompletionStage<Integer> openStream(StreamPurpose purpose) {
        CompletableFuture<Integer> result = new CompletableFuture<>();

        submit(new Command() {
            @Override
            protected void execute() {
                Objects.requireNonNull(purpose, "purpose");

                int streamId = state.openNewStream(purpose);
                if (!state.managed()) {
                    result.complete(streamId);
                    return;
                }
                try {
                    control(OPEN, streamId, purpose).whenComplete((receipt, error) -> {
                        if (error == null) result.complete(streamId);
                        else result.completeExceptionally(error);
                    });
                } catch (RuntimeException ex) {
                    removeStream(streamId, ex);
                    throw ex;
                }
            }

            @Override
            void fail(Throwable cause) {
                result.completeExceptionally(cause);
            }
        });

        return result.minimalCompletionStage();
    }

    public void enqueueSend(
        int streamId,
        String messageId,
        byte[] payload,
        Instant deadline,
        CompletableFuture<SendReceipt> result
    ) {
        Objects.requireNonNull(result, "result");

        final byte[] ownedPayload;
        final long startedAtNanos;
        final long timeoutNanos;

        try {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(payload, "payload");
            Objects.requireNonNull(deadline, "deadline");

            if (messageId.isBlank()
                || messageId.length() > ProtocolLimits.MAX_MESSAGE_ID_BYTES) {
                throw new IllegalArgumentException("Invalid messageId.");
            }

            if (payload.length > ProtocolLimits.MAX_APP_MESSAGE_BYTES) {
                throw new IllegalArgumentException("Message is too large.");
            }

            startedAtNanos = System.nanoTime();

            Duration remaining = Duration.between(
                Instant.now(),
                deadline
            );

            if (remaining.isZero() || remaining.isNegative()) {
                throw new ProtocolException(
                    ErrorCode.TIMEOUT,
                    "Send deadline has already expired.",
                    false
                );
            }

            if (remaining.compareTo(MAX_SEND_WAIT) > 0) {
                throw new IllegalArgumentException(
                    "Send deadline is too far in the future."
                );
            }

            timeoutNanos = remaining.toNanos();

            ownedPayload = payload.clone();
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
            return;
        }

        submit(new Command() {
            @Override
            protected void execute() {
                if (state.isManagement(streamId)) throw new IllegalArgumentException("Reserved stream");
                state.admitSend(
                    streamId,
                    messageId,
                    ownedPayload,
                    startedAtNanos,
                    timeoutNanos,
                    System.nanoTime(),
                    result
                );

            }

            @Override
            void fail(Throwable cause) {
                result.completeExceptionally(cause);
            }
        });
    }

    public void run() {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException(
                "PeerLoop must be run exactly once."
            );
        }

        Throwable failure = null;

        try {
            while (accepting) {
                Command command = commandQueue.poll(
                    state.getSendScheduler().size() > 0 ? 1 : POLL_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS
                );

                if (command != null) {
                    if (accepting) {
                        command.run();
                    }
                    else {
                        command.fail(closedError());
                    }
                }

                if (!accepting) {
                    break;
                }

                state.pumpReceived(peerId, events);
                state.getAckTracker().updateReceiverCredit(state.receiverCredit(events));
                if (!processSendResult()) {
                    if (accepting) failure = new ProtocolException(
                        ErrorCode.IO_ERROR, "UDP endpoint is closed.", false);
                    break; // expected I/O lifecycle failure, not an uncaught owner exception
                }

                state.onTimer(
                    System.nanoTime(),
                    state.getLossDetector().rtoNanos(),
                    MAX_RETRY_SCHEDULES
                );

                if (dispatcher != null) {
                    dispatcher.dispatchNext(outbound, dataBudget.getAsInt(), System.nanoTime());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            failure = new ProtocolException(
                ErrorCode.CANCELLED,
                "Peer loop was interrupted.",
                false,
                e
            );
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            synchronized (lifecycleLock) {
                accepting = false;
            }

            Throwable reason = failure != null ? failure : closedError();

            Command pending;
            while ((pending = commandQueue.poll()) != null) {
                pending.fail(reason);
            }
            
            if (dispatcher != null) {
                dispatcher.close();
            }

            state.closeAll(reason);

            if (failure == null) {
                terminated.complete(null);
            }
            else {
                terminated.completeExceptionally(failure);
            }
        }
    }

    public CompletionStage<Void> termination() { return terminated.minimalCompletionStage(); }

    public CompletionStage<Void> shutdown() {
        synchronized (lifecycleLock) {
            accepting = false;
        }

        return terminated.minimalCompletionStage();
    }

    private static ProtocolException closedError() {
        return new ProtocolException(
            ErrorCode.CANCELLED,
            "Peer loop is closing or closed.",
            false
        );
    }

    public CompletionStage<Void> closeStream(int streamId) {
        CompletableFuture<Void> result = new CompletableFuture<>();

        submit(new Command() {
            @Override
            protected void execute() {
                if (state.isManagement(streamId)) throw new IllegalArgumentException("Reserved stream");
                if (state.getStream(streamId) != null && state.managed()) {
                    var receipt = control(CLOSE, streamId, null);
                    removeStream(streamId, closedError());
                    receipt.whenComplete((ok, error) -> {
                        if (error == null) result.complete(null);
                        else result.completeExceptionally(error);
                    });
                    return;
                }
                removeStream(streamId, closedError());
                result.complete(null);
            }

            @Override
            void fail(Throwable cause) {
                result.completeExceptionally(cause);
            }
        });

        return result.minimalCompletionStage();
    }

    public CompletionStage<Void> attachSender(
        int sessionId,
        PeerDispatcher.PacketSealer sealer,
        UdpSendWorker.Port port,
        IntSupplier allowedDataWireBytes
    ) {
        return attach(sessionId, sealer, port, (now, flight) -> allowedDataWireBytes.getAsInt(), null);
    }

    CompletionStage<Void> attach(int sessionId, PeerDispatcher.PacketSealer sealer, UdpSendWorker.Port port,
            TransportFeedback feedback, Boolean client) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        submit(new Command() {
            @Override
            protected void execute() {
                if (dispatcher != null) {
                    throw new IllegalStateException("Sender is already attached.");
                }

                Objects.requireNonNull(sealer, "sealer");
                Objects.requireNonNull(port, "port");
                Objects.requireNonNull(feedback, "feedback");

                if (!port.isOpen()) {
                    throw new IllegalStateException("UDP send worker is closed.");
                }

                dispatcher = new PeerDispatcher(state, sessionId, sealer);

                outbound = port;
                port.onResult(() -> offerInbound(() -> {}));
                dataBudget = () -> feedback.allowedBytes(System.nanoTime(), state.getLossDetector().inFlightBytes());
                state.getLossDetector().feedback(feedback);
                if (client != null) {
                    state.configureStreams(client);
                    state.onStreamFailure = (id, error) -> {
                        if (applyingClosure) return;
                        if (id == MANAGEMENT) { shutdown(); return; }
                        try { control(RESET, id, null); }
                        catch (RuntimeException unavailable) { shutdown(); }
                    };
                }

                result.complete(null);
            }

            @Override
            void fail(Throwable cause) {
                result.completeExceptionally(cause);
            }
        });

        return result.minimalCompletionStage();
    }

    // Input has already passed source binding, authentication and wire validation.
    boolean offerData(PacketHeader header,
                      MessageSegment segment) {
        return offerInbound(() -> {
            if (state.isManagement(header.streamId())) {
                if (applyControl(segment)) state.getAckTracker().markReceived(header.packetNumber());
                return;
            }
            var stream = state.getStream(header.streamId());
            if (stream == null) return;
            var admission = stream.getReassembler().accept(segment);
            if (admission != Reassembler.AdmissionResult.NO_CREDIT) {
                state.getAckTracker().markReceived(header.packetNumber());
            }
        });
    }

    private CompletableFuture<SendReceipt> control(byte operation, int stream, StreamPurpose purpose) {
        int purposeId = purpose == null ? 0 : switch (purpose) {
            case CONTROL -> 1; case CHAT -> 2; case FILE -> 3;
        };
        byte[] bytes = ByteBuffer.allocate(6).put(operation).putInt(stream).put((byte)purposeId).array();
        var result = new CompletableFuture<SendReceipt>();
        long now = System.nanoTime();
        state.admitSend(MANAGEMENT, "control-" + nextControlId++, bytes, now,
            TimeUnit.SECONDS.toNanos(30), now, result);
        return result;
    }

    private void removeStream(int id, Throwable reason) {
        applyingClosure = true;
        try { state.closeStream(id, reason); }
        finally { applyingClosure = false; }
    }

    private boolean applyControl(MessageSegment segment) {
        if (segment.fragmentCount() != 1 || segment.totalMessageBytes() != 6) return false;
        if (segment.firstSequence() < nextControlSequence) return true;
        if (segment.firstSequence() != nextControlSequence) return false;
        var buffer = ByteBuffer.wrap(segment.data());
        byte operation = buffer.get();
        int id = buffer.getInt();
        byte purpose = buffer.get();
        if (id <= MANAGEMENT) return false;
        if (operation == OPEN) {
            var kind = switch (purpose) {
                case 1 -> StreamPurpose.CONTROL; case 2 -> StreamPurpose.CHAT; case 3 -> StreamPurpose.FILE;
                default -> throw new IllegalArgumentException("Invalid stream purpose");
            };
            if (!state.acceptOpen(id, kind)) return false;
        } else if ((operation == CLOSE || operation == RESET) && purpose == 0) {
            var stream = state.getStream(id);
            if (stream != null) {
                while (events.transfer(peerId, stream)) { /* Drain ready messages before closure. */ }
                if (stream.getReassembler().hasCompletedInOrder()) return false;
                // CLOSE may overtake the ACK for a terminal application message.
                // Keep the sender alive until its ACK or deadline; RESET still aborts immediately.
                if (operation == CLOSE && state.hasPendingSends(id)) return false;
                String reason = operation == RESET ? "Remote stream reset" : "Remote stream closed";
                if (!events.offer(new TransportEvent.StreamClosed(peerId, id, reason)))
                    return false;
                removeStream(id, new ProtocolException(ErrorCode.CANCELLED, reason, false));
            }
        } else return false;
        nextControlSequence++;
        return true;
    }

    boolean offerAck(long packetNumber, AckFrame ack) {
        long receivedAt = System.nanoTime();
        return offerInbound(() -> {
            if (dispatcher != null) dispatcher.onAuthenticatedAck(packetNumber, ack, receivedAt);
        });
    }

    private boolean offerInbound(Runnable operation) {
        Command command = new Command() {
            @Override protected void execute() {
                try { operation.run(); }
                catch (IllegalArgumentException invalidPacket) {
                    // Reject inconsistent fragment metadata without acknowledging it.
                }
            }
            @Override void fail(Throwable cause) {
                // Inbound UDP commands have no application future.
            }
        };
        synchronized (lifecycleLock) {
            return accepting && commandQueue.offer(command);
        }
    }

    private boolean processSendResult() {
        if (dispatcher == null) {
            return true;
        }

        UdpSendWorker.SendResult result = outbound.pollResult();

        if (result != null) {
            if (result.succeeded()) {
                dispatcher.onWriteSucceeded(result.packetNumber(), result.sentAtNanos());
            }
            else {
                dispatcher.onWriteFailed(result.packetNumber(), result.failure());
            }
        }

        return outbound.isOpen();
    }
}
