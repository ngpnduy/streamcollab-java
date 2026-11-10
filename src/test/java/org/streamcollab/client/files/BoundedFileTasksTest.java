package org.streamcollab.client.files;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class BoundedFileTasksTest {
    @Test void rejectsBeforeSubmittingAndReleasesCapacity() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondRan = new AtomicBoolean();
        try (var tasks = new BoundedFileTasks(1)) {
            var first = tasks.submit(() -> { started.countDown(); release.await(); return 1; });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            var rejected = tasks.submit(() -> { secondRan.set(true); return 2; });
            var failure = assertThrows(ExecutionException.class, () -> rejected.toCompletableFuture().get());
            assertEquals(FileFailure.Code.BACKPRESSURE, ((FileFailure) failure.getCause()).code());
            assertFalse(secondRan.get());
            release.countDown();
            assertEquals(1, first.toCompletableFuture().get(2, TimeUnit.SECONDS));
        } finally { release.countDown(); }
    }

    @Test void closeInterruptsAdmittedWorkAndRejectsNewWork() throws Exception {
        var started = new CountDownLatch(1);
        var tasks = new BoundedFileTasks(1);
        var first = tasks.submit(() -> { started.countDown(); new CountDownLatch(1).await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        tasks.close();
        var interrupted = assertThrows(ExecutionException.class, () -> first.toCompletableFuture().get(2, TimeUnit.SECONDS));
        assertEquals(FileFailure.Code.SESSION_EXPIRED, ((FileFailure) interrupted.getCause()).code());
        var rejected = assertThrows(ExecutionException.class, () -> tasks.submit(() -> null).toCompletableFuture().get());
        assertEquals(FileFailure.Code.SESSION_EXPIRED, ((FileFailure) rejected.getCause()).code());
    }
}
