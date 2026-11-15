package org.streamcollab.fixtures;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.SocketAddress;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.streamcollab.shared.transport.internal.DatagramIo;

/** Seeded wire impairment after sealing, before real UDP send. Endpoints and ciphertext stay intact. */
public final class ImpairedDatagramIo extends DatagramIo {
    public record Profile(double loss, int delayMs, double duplicate, double reorder, long seed) {
        public Profile {
            if (!Double.isFinite(loss) || loss < 0 || loss > 1 || delayMs < 0 || delayMs > 5000
                    || !Double.isFinite(duplicate) || duplicate < 0 || duplicate > 1
                    || !Double.isFinite(reorder) || reorder < 0 || reorder > 1)
                throw new IllegalArgumentException("Invalid network impairment profile");
        }
    }
    public static final class Stats {
        public final AtomicLong sent = new AtomicLong();
        public final AtomicLong dropped = new AtomicLong();
        public final AtomicLong duplicated = new AtomicLong();
        public final AtomicLong reordered = new AtomicLong();
        public final AtomicLong overflow = new AtomicLong();
        public final AtomicInteger peakQueued = new AtomicInteger();
        public final ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
    }

    private static final int CAPACITY = 256;
    private final Profile profile;
    private final Stats stats;
    private final Random random;
    private final Semaphore slots = new Semaphore(CAPACITY);
    private final ScheduledThreadPoolExecutor network = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("simulated-network").factory());

    public ImpairedDatagramIo(DatagramSocket socket, int limit, Profile profile, Stats stats) {
        super(socket, limit);
        this.profile = profile;
        this.stats = stats;
        random = new Random(profile.seed());
        network.setRemoveOnCancelPolicy(true);
        network.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    @Override public synchronized void send(byte[] data, SocketAddress destination) throws IOException {
        if (isClosed()) throw new IOException("Simulator closed");
        stats.sent.incrementAndGet();
        if (random.nextDouble() < profile.loss()) {
            stats.dropped.incrementAndGet();
            return;
        }
        int delay = profile.delayMs();
        if (random.nextDouble() < profile.reorder()) {
            delay += Math.max(20, profile.delayMs() * 2);
            stats.reordered.incrementAndGet();
        }
        schedule(data.clone(), destination, delay);
        if (random.nextDouble() < profile.duplicate()) {
            stats.duplicated.incrementAndGet();
            schedule(data.clone(), destination, delay + 1);
        }
    }

    private void schedule(byte[] data, SocketAddress destination, int delay) {
        if (!slots.tryAcquire()) {
            stats.overflow.incrementAndGet();
            return;
        }
        stats.peakQueued.accumulateAndGet(CAPACITY - slots.availablePermits(), Math::max);
        try {
            network.schedule(() -> {
                try { super.send(data, destination); }
                catch (IOException error) {
                    if (!isClosed()) stats.errors.add(error.getClass().getSimpleName());
                } finally { slots.release(); }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closed) { slots.release(); }
    }

    @Override public synchronized void close() {
        super.close();
        network.shutdownNow();
    }
}
