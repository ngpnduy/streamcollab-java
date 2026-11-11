package org.streamcollab.client.files;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/** Admission is bounded before a virtual thread is submitted, including waiting tasks. */
final class BoundedFileTasks implements AutoCloseable {
    @FunctionalInterface interface Work<T> { T run() throws Exception; }
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits;
    private boolean closed;

    BoundedFileTasks(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        permits = new Semaphore(capacity);
    }

    synchronized <T> CompletionStage<T> submit(Work<T> work) {
        if (closed) return CompletableFuture.failedFuture(new FileFailure(FileFailure.Code.SESSION_EXPIRED));
        if (!permits.tryAcquire()) return CompletableFuture.failedFuture(new FileFailure(FileFailure.Code.BACKPRESSURE));
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try { result.complete(work.run()); }
                catch (Exception error) { result.completeExceptionally(FileFailure.from(error)); }
                finally { permits.release(); }
            });
        } catch (RejectedExecutionException error) {
            permits.release();
            result.completeExceptionally(new FileFailure(FileFailure.Code.SESSION_EXPIRED, error));
        }
        return result.minimalCompletionStage();
    }

    @Override public synchronized void close() {
        closed = true;
        executor.shutdownNow();
    }
}
