package org.streamcollab.server.presence;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.HeartbeatAck;
import org.streamcollab.server.routing.Messages.PresenceUpdate;
import org.streamcollab.server.routing.Messages.UserEntry;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.server.sessions.SessionManager;

/**
 * Heartbeat handling and presence snapshots.
 *
 * <p>Presence is published as full snapshots ({@code PRESENCE_UPDATE {revision, users}}) whose
 * revision increases whenever the online set changes. A single publisher thread owns
 * publication: session events only set a "dirty" flag and signal it. The publisher waits
 * {@code coalesceMs} so that a burst (e.g. 20 logins) produces one snapshot instead of 20, and
 * re-sends the current snapshot every {@code refreshMs} so a client that missed one (outbound
 * window full) converges. Clients ignore revisions they already have.
 */
public final class PresenceService implements SessionListener {
    private static final System.Logger LOG = System.getLogger(PresenceService.class.getName());

    private final SessionManager sessions;
    private final OutboundSender out;
    private final ServerClock clock;
    private final long coalesceMs;
    private final long refreshMs;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private boolean dirty;
    private volatile boolean running;
    private Thread publisher;

    private final AtomicLong revision = new AtomicLong();
    private volatile PresenceUpdate current = new PresenceUpdate(0, List.of());

    public PresenceService(SessionManager sessions, OutboundSender out, ServerClock clock, long coalesceMs,
                           long refreshMs) {
        this.sessions = sessions;
        this.out = out;
        this.clock = clock;
        this.coalesceMs = coalesceMs;
        this.refreshMs = refreshMs;
    }

    public void start() {
        running = true;
        publisher = Thread.ofVirtual().name("presence-publisher").start(this::run);
    }

    public void stop() {
        running = false;
        if (publisher != null) {
            publisher.interrupt();
        }
    }

    /** Latest published snapshot ({@code get_online_users()}). */
    public PresenceUpdate snapshot() {
        return current;
    }

    /** Builds the current online list without publishing. */
    public List<UserEntry> onlineUsers() {
        List<UserEntry> users = new ArrayList<>();
        for (Session s : sessions.activeSessions()) {
            users.add(new UserEntry(s.userId(), s.displayName(), "ONLINE"));
        }
        return users;
    }

    /** HEARTBEAT: liveness was already recorded by the dispatcher; echo for RTT/server-loss detection. */
    public void onHeartbeat(Session session, Messages.Heartbeat hb) {
        out.trySend(session, StreamKey.control(), new HeartbeatAck(hb.timestamp(), clock.now()));
    }

    @Override
    public void onSessionActivated(Session session) {
        markDirty();
    }

    @Override
    public void onSessionEnded(Session session, EndReason reason) {
        if (reason != EndReason.SERVER_SHUTDOWN) {
            markDirty();
        }
    }

    public void markDirty() {
        lock.lock();
        try {
            dirty = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Publishes immediately if something changed; used by tests and the publisher loop. */
    public PresenceUpdate publishNow() {
        List<UserEntry> users = onlineUsers();
        PresenceUpdate update;
        synchronized (this) {
            if (!users.equals(current.users()) || current.revision() == 0) {
                update = new PresenceUpdate(revision.incrementAndGet(), users);
                current = update;
            } else {
                update = current;
            }
        }
        broadcast(update);
        return update;
    }

    private void broadcast(PresenceUpdate update) {
        int skipped = 0;
        for (Session s : sessions.activeSessions()) {
            if (!out.trySend(s, StreamKey.control(), update)) {
                skipped++;
            }
        }
        if (skipped > 0) {
            LOG.log(System.Logger.Level.DEBUG, "presence rev {0}: {1} session(s) skipped, will refresh",
                    update.revision(), skipped);
        }
    }

    private void run() {
        while (running) {
            try {
                boolean wasDirty;
                lock.lock();
                try {
                    if (!dirty) {
                        changed.await(refreshMs, TimeUnit.MILLISECONDS);
                    }
                    wasDirty = dirty;
                } finally {
                    lock.unlock();
                }
                if (wasDirty) {
                    Thread.sleep(coalesceMs); // let a burst of changes accumulate
                    lock.lock();
                    try {
                        dirty = false;
                    } finally {
                        lock.unlock();
                    }
                    publishNow();
                } else {
                    broadcast(current); // periodic refresh, same revision
                }
            } catch (InterruptedException e) {
                if (!running) {
                    return;
                }
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "presence publisher error", e);
            }
        }
    }
}
