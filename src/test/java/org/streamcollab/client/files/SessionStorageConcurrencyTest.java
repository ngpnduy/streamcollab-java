package org.streamcollab.client.files;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SessionStorageConcurrencyTest {
    @TempDir Path root;

    @Test @Timeout(30)
    void simultaneousStartupAndCleanupPreserveEveryLiveSession() throws Exception {
        // Repeated concurrent starts reproduced the original owner-lock race.
        for (int round = 0; round < 25; round++) {
            var start = new CyclicBarrier(8);
            var live = new CyclicBarrier(8);
            List<Future<Void>> results = new ArrayList<>();
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 8; i++) {
                    String content = round + ":" + i;
                    results.add(workers.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        try (var storage = new SessionStorage(root)) {
                            Path payload = storage.directory.resolve("payload");
                            Files.writeString(payload, content);
                            live.await(5, TimeUnit.SECONDS);
                            assertEquals(content, Files.readString(payload));
                        }
                        return null;
                    }));
                }
                for (var result : results) result.get(10, TimeUnit.SECONDS);
            }
        }
        try (var remaining = Files.list(root)) {
            assertEquals(List.of(SessionStorage.ROOT_LOCK), remaining.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test @Timeout(30)
    void anotherProcessCannotReapLiveStorageAndCrashStorageIsReaped() throws Exception {
        Path ready = root.resolve("child-ready");
        Path release = root.resolve("child-release");
        Path storageRoot = root.resolve("storage");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(SessionStorage.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator
                + Path.of(SessionStorageProcessProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path log = root.resolve("child.log");
        Process child = new ProcessBuilder(java, "-cp", classpath, SessionStorageProcessProbe.class.getName(),
                storageRoot.toString(), ready.toString(), release.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(Files.exists(ready), () -> "Child failed before ready; log: " + log);
            Path childDirectory = Path.of(Files.readString(ready));
            try (var other = new SessionStorage(storageRoot)) {
                assertEquals("child-owned", Files.readString(childDirectory.resolve("payload")));
            }
            // Kill without close to model a crashed agent and release its OS locks.
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            try (var recovered = new SessionStorage(storageRoot)) {
                assertFalse(Files.exists(childDirectory));
                assertTrue(Files.isDirectory(recovered.directory));
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            child.waitFor(5, TimeUnit.SECONDS);
        }
    }
}
