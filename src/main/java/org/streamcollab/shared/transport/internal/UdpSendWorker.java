package org.streamcollab.shared.transport.internal;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class UdpSendWorker implements AutoCloseable {
    public record SendResult(
        long packetNumber,
        long sentAtNanos,
        Throwable failure
    ) {
        public boolean succeeded() {
            return failure == null;
        }
    }

    private record Request(
        Port port,
        long packetNumber,
        byte[] datagram
    ) {}

    public final class Port implements  PeerDispatcher.OutboundPort {
        private volatile SocketAddress destination;

        private final ArrayBlockingQueue<SendResult> results = new ArrayBlockingQueue<>(1);

        private boolean occupied;
        private volatile Runnable resultReady = () -> {};

        void onResult(Runnable callback) { resultReady = Objects.requireNonNull(callback); }

        private Port(SocketAddress destination) {
            this.destination = destination;
        }

        @Override
        public boolean offer(PeerDispatcher.WriteAttempt attempt) {
            Objects.requireNonNull(attempt, "attempt");

            return offerOwned(attempt.packetNumber(), attempt.datagram());
        }

        // The caller transfers exclusive ownership of the sealed datagram.
        boolean offerOwned(long packetNumber, byte[] datagram) {
            synchronized(lifecycleLock) {
                if (!accepting) {
                    // Closing can race with the peer owner's isOpen check. No
                    // ownership/result slot is acquired for a rejected offer.
                    return false;
                }

                if (occupied) {
                    return false;
                }

                occupied = true;

                if (!requests.offer(new Request(this, packetNumber, datagram))) {
                    occupied = false;
                    return false;
                }

                return true;
            }
        }

        /** Move an existing session only after the new endpoint has been verified. */
        public void rebind(SocketAddress endpoint) { destination = Objects.requireNonNull(endpoint); }

        public SendResult pollResult() {
            synchronized (lifecycleLock) {
                SendResult result = results.poll();

                if (result != null) {
                    occupied = false;
                }

                return result;
            }
        }

        public boolean isOpen() {
            return accepting;
        }

        private void publish(SendResult result) {
            if (!results.offer(result)) {
                throw new IllegalStateException("Send-result mailbox invariant violated");
            }
            resultReady.run();
        }
    }

    private final DatagramIo io;
    private final ArrayBlockingQueue<Request> requests;
    private final Object lifecycleLock = new Object();

    private final CompletableFuture<Void> stopped = new CompletableFuture<>();

    private volatile boolean accepting = true;
    private final Thread thread;

    public UdpSendWorker(DatagramIo io, int capacity) {
        this.io = Objects.requireNonNull(io, "io");

        if (capacity <= 0) {
            throw new IllegalArgumentException("Invalid queue capacity.");
        }

        this.requests = new ArrayBlockingQueue<>(capacity);

        this.thread = Thread.ofVirtual()
            .name("udp-send-worker")
            .unstarted(this::run);

        this.thread.start();
    }

    public Port createPort(SocketAddress destination) {
        Objects.requireNonNull(destination, "destination");

        synchronized (lifecycleLock) {
            if (!accepting) {
                throw new IllegalStateException("Worker is closed.");
            }

            return new Port(destination);
        }
    }

    public CompletionStage<Void> termination() {
        return stopped.minimalCompletionStage();
    }

    private void run() {
        Request current = null;
        Throwable fatalFailure = null;

        try {
            while (accepting) {
                current = requests.take();

                SendResult result;

                try {
                    io.send(
                        current.datagram(),
                        current.port().destination
                    );

                    result = new SendResult(
                        current.packetNumber(),
                        System.nanoTime(),
                        null
                    );
                } catch (IOException | RuntimeException e) {
                    result = new SendResult(
                        current.packetNumber(),
                        0,
                        e);
                }

                current.port().publish(result);
                current = null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            fatalFailure = e;
            throw e;
        } finally {
            synchronized(lifecycleLock) {
                accepting = false;
            }

            io.close();

            Throwable reason = fatalFailure != null ? fatalFailure : new IOException("UDP send worker stopped.");

            if (current != null) {
                current.port().publish(new SendResult(
                    current.packetNumber(),
                    0,
                    reason
                ));
            }

            Request queued;
            while ((queued = requests.poll()) != null) {
                queued.port().publish(new SendResult(
                    queued.packetNumber(),
                    0,
                    reason
                ));
            }

            if (fatalFailure == null) {
                stopped.complete(null);
            }
            else {
                stopped.completeExceptionally(fatalFailure);
            }
        }
    }

    @Override
    public void close() {
        synchronized (lifecycleLock) {
            accepting = false;
        }

        io.close();
        thread.interrupt();
    }
}
