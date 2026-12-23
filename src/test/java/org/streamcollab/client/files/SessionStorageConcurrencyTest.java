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
    void scanningLocalSessionsPreservesTheirLocksAgainstOtherProcesses() throws Exception {
        Path storageRoot = root.resolve("storage");
        Path ready = root.resolve("child-ready");
        try (var first = new SessionStorage(storageRoot)) {
            Path payload = Files.writeString(first.directory.resolve("payload"), "live transfer");
            // Opening a second session scans the first session's owner marker.
            try (var second = new SessionStorage(storageRoot)) {
                Process child = startProbe(storageRoot, ready, root.resolve("release"), "session");
                try {
                    awaitReady(ready, child);
                    assertTrue(Files.exists(payload), "The child reaped an active local session");
                    assertEquals("live transfer", Files.readString(payload));
                    assertTrue(Files.isDirectory(second.directory));
                } finally {
                    child.destroyForcibly();
                    child.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test @Timeout(30)
    void anotherProcessCannotReapLiveStorageAndCrashStorageIsReaped() throws Exception {
        Path ready = root.resolve("child-ready");
        Path release = root.resolve("child-release");
        Path storageRoot = root.resolve("storage");
        Process child = startProbe(storageRoot, ready, release, "session");
        try {
            awaitReady(ready, child);
            Path childDirectory = Path.of(Files.readString(ready));
            try (var other = new SessionStorage(storageRoot)) {
                assertEquals("child-owned", Files.readString(childDirectory.resolve("payload")));
            }
            // Kill without close to model a crashed agent and release its OS locks.
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            try (var recovered = new SessionStorage(storageRoot)) {
                assertFalse(Files.exists(childDirectory), () -> "Abandoned directory still exists: " + childDirectory);
                assertTrue(Files.isDirectory(recovered.directory));
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            child.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test @Timeout(30)
    void retriesWhenAnExitedOwnersMarkerRemainsLockedBriefly() throws Exception {
        Path storageRoot = Files.createDirectory(root.resolve("storage"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var exited = new ProcessBuilder(java, "-version").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(exited.waitFor(5, TimeUnit.SECONDS));
        Path abandoned = Files.createDirectory(storageRoot.resolve("file-session-p" + exited.pid() + "-regression"));
        Files.createFile(abandoned.resolve(".streamcollab-owner"));
        Path ready = root.resolve("ready");
        Path release = root.resolve("release");
        // A second JVM holds the dead owner's marker to model a delayed OS unlock,
        // including on hosts that normally release it immediately at process exit.
        Process holder = startProbe(abandoned, ready, release, "hold-marker");
        try {
            awaitReady(ready, holder);
            Files.createFile(release);
            try (var recovered = new SessionStorage(storageRoot)) {
                assertFalse(Files.exists(abandoned), "One recovery scan must retry a transient owner lock");
                assertTrue(Files.isDirectory(recovered.directory));
            }
        } finally {
            holder.destroyForcibly();
            holder.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private void awaitReady(Path ready, Process child) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(Files.exists(ready), () -> "Child failed before ready; log: " + root.resolve("child.log"));
    }

    private Process startProbe(Path location, Path ready, Path release, String mode) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(SessionStorage.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator
                + Path.of(SessionStorageProcessProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path log = root.resolve("child.log");
        return new ProcessBuilder(java, "-cp", classpath, SessionStorageProcessProbe.class.getName(),
                location.toString(), ready.toString(), release.toString(), mode)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }
}
