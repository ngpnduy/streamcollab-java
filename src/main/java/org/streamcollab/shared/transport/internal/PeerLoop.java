package org.streamcollab.shared.transport.internal;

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
    private final PeerState state;
    private final LinkedBlockingQueue<Command> commandQueue;
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean accepting = true;
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();

    public PeerLoop(String peerId, int capacity) {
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
                result.complete(streamId);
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
                    POLL_TIMEOUT_MS,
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

                state.expireMessages(System.nanoTime());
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
            
            state.closeAll(reason);

            if (failure == null) {
                terminated.complete(null);
            }
            else {
                terminated.completeExceptionally(failure);
            }
        }
    }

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
            state.closeStream(
                streamId,
                new ProtocolException(
                    ErrorCode.CANCELLED,
                    "Stream was closed locally.",
                    false
                )
            );

            result.complete(null);
        }

        @Override
        void fail(Throwable cause) {
            result.completeExceptionally(cause);
        }
    });

    return result.minimalCompletionStage();
}
}
