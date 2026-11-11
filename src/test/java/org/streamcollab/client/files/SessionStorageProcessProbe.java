package org.streamcollab.client.files;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Separate JVM fixture for verifying cross-process owner locks and crash recovery. */
public final class SessionStorageProcessProbe {
    private SessionStorageProcessProbe() {}

    public static void main(String[] args) throws Exception {
        try (var storage = new SessionStorage(Path.of(args[0]))) {
            Files.writeString(storage.directory.resolve("payload"), "child-owned");
            Files.writeString(Path.of(args[1]), storage.directory.toString());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(Path.of(args[2])) && System.nanoTime() < deadline) Thread.sleep(10);
        }
    }
}
