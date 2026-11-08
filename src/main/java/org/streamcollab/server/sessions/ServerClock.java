package org.streamcollab.server.sessions;

import java.time.Instant;

/**
 * Time source. Monotonic {@link #nanoTime()} is used for timeouts; {@link #now()} only for
 * user-facing UTC timestamps. Tests inject a manual clock.
 */
public interface ServerClock {
    long nanoTime();

    Instant now();

    ServerClock SYSTEM = new ServerClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public Instant now() {
            return Instant.now();
        }
    };
}
