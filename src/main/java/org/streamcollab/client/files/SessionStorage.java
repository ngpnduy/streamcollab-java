package org.streamcollab.client.files;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Reaps only marked, unlocked directories. Publication and cleanup are coordinated
 * across threads and processes sharing the same canonical storage root. */
final class SessionStorage implements AutoCloseable {
    private static final String MARKER = ".streamcollab-owner";
    // Keep the PID outside the locked file: Windows byte-range locks can prevent reads.
    private static final String PID_PREFIX = "file-session-p";
    private static final long UNLOCK_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);
    static final String ROOT_LOCK = ".streamcollab-root.lock";
    // Stripes avoid an unbounded registry of per-root monitors. FileLock alone throws
    // OverlappingFileLockException rather than waiting for another thread in this JVM.
    private static final Object[] ROOT_MONITORS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    // Closing a second descriptor for the same marker can release this JVM's
    // POSIX lock. Skip local leases before opening a marker during a scan.
    private static final Set<Path> LOCAL_LEASES = ConcurrentHashMap.newKeySet();

    final Path directory;
    private final Path root;
    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    private record Lease(Path directory, FileChannel channel, FileLock lock) {}
    @FunctionalInterface private interface IoWork<T> { T run() throws IOException; }

    SessionStorage(Path requestedRoot) throws IOException {
        Files.createDirectories(requestedRoot);
        root = requestedRoot.toRealPath();
        Lease lease = withRootLock(() -> {
            reapAbandoned();
            Path created = Files.createTempDirectory(root, PID_PREFIX + ProcessHandle.current().pid() + "-");
            FileChannel owner = null;
            try {
                owner = FileChannel.open(created.resolve(MARKER), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                Lease acquired = new Lease(created, owner, owner.lock());
                LOCAL_LEASES.add(created);
                return acquired;
            } catch (IOException | RuntimeException failure) {
                if (owner != null) {
                    try { owner.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                }
                try {
                    Files.deleteIfExists(created.resolve(MARKER));
                    Files.deleteIfExists(created);
                } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        });
        directory = lease.directory();
        channel = lease.channel();
        lock = lease.lock();
    }

    private <T> T withRootLock(IoWork<T> work) throws IOException {
        Object monitor = ROOT_MONITORS[Math.floorMod(root.hashCode(), ROOT_MONITORS.length)];
        synchronized (monitor) {
            // Never delete this file: replacing its inode would allow two processes
            // to hold different locks for what appears to be the same root.
            try (FileChannel guard = FileChannel.open(root.resolve(ROOT_LOCK), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock ignored = guard.lock()) {
                return work.run();
            }
        }
    }

    /** The root lock prevents another constructor from seeing an unacquired owner marker. */
    private void reapAbandoned() throws IOException {
        long retryDeadline = System.nanoTime() + UNLOCK_GRACE_NANOS;
        try (var entries = Files.newDirectoryStream(root, "file-session-*")) {
            for (Path candidate : entries) {
                if (LOCAL_LEASES.contains(candidate)) continue;
                Path marker = candidate.resolve(MARKER);
                if (Files.isSymbolicLink(candidate) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var old = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    try (var lease = tryOwnerLock(old, candidate, retryDeadline)) {
                        if (lease == null) continue;
                        removeContents(candidate);
                    }
                } catch (OverlappingFileLockException liveOwner) {
                    continue;
                }
                // Release/close the marker first so this also works on Windows.
                Files.deleteIfExists(marker);
                Files.deleteIfExists(candidate);
            }
        }
    }

    private static FileLock tryOwnerLock(FileChannel channel, Path directory, long deadline) throws IOException {
        FileLock lease = channel.tryLock();
        if (lease != null || !ownerHasExited(directory)) return lease;

        // Abrupt process exit can precede byte-range lock release on Windows.
        // Share one time budget across the scan while holding the root guard.
        while (lease == null) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                var failure = new InterruptedIOException("Interrupted while waiting for an abandoned session lock");
                failure.initCause(interrupted);
                throw failure;
            }
            lease = channel.tryLock();
        }
        return lease;
    }

    private static boolean ownerHasExited(Path directory) {
        String name = directory.getFileName().toString();
        if (!name.startsWith(PID_PREFIX)) return false;
        int end = name.indexOf('-', PID_PREFIX.length());
        if (end < 0) return false;
        try {
            long pid = Long.parseLong(name.substring(PID_PREFIX.length(), end));
            return pid > 0 && ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty();
        } catch (NumberFormatException | SecurityException | UnsupportedOperationException unknownOwner) {
            return false;
        }
    }

    private static void removeContents(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (!path.equals(directory) && !path.equals(directory.resolve(MARKER))) Files.deleteIfExists(path);
            }
        }
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        withRootLock(() -> {
            try { removeContents(directory); }
            finally {
                try { lock.release(); }
                finally {
                    try { channel.close(); }
                    finally {
                        LOCAL_LEASES.remove(directory);
                        closed = true;
                    }
                }
            }
            Files.deleteIfExists(directory.resolve(MARKER));
            Files.deleteIfExists(directory);
            return null;
        });
    }
}
