package org.streamcollab.client.files;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Separate JVM fixture for verifying cross-process owner locks and crash recovery. */
public final class SessionStorageProcessProbe {
    private SessionStorageProcessProbe() {}

    public static void main(String[] args) throws Exception {
        Path location = Path.of(args[0]);
        Path ready = Path.of(args[1]);
        Path release = Path.of(args[2]);
        if (args[3].equals("hold-marker")) {
            try (var marker = FileChannel.open(location.resolve(".streamcollab-owner"), StandardOpenOption.WRITE);
                 var lock = marker.lock()) {
                signalAndAwaitRelease(location, ready, release);
                Thread.sleep(350);
            }
            return;
        }
        try (var storage = new SessionStorage(location)) {
            Files.writeString(storage.directory.resolve("payload"), "child-owned");
            signalAndAwaitRelease(storage.directory, ready, release);
        }
    }

    private static void signalAndAwaitRelease(Path directory, Path ready, Path release) throws Exception {
        Path pending = ready.resolveSibling(ready.getFileName() + ".pending");
        Files.writeString(pending, directory.toString());
        Files.move(pending, ready, StandardCopyOption.ATOMIC_MOVE);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(10);
    }
}
