package org.streamcollab.server.app;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.streamcollab.server.auth.AccountStore;
import org.streamcollab.server.auth.Authenticator;
import org.streamcollab.server.auth.PasswordHasher;
import org.streamcollab.server.presence.PresenceService;
import org.streamcollab.server.routing.ChatRouter;
import org.streamcollab.server.routing.FileRelay;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.Router;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.server.sessions.SessionManager;

/**
 * Composition root of the server: builds every module, wires session listeners in a fixed
 * order, and owns startup/shutdown. Used by {@link ServerMain} and by integration tests.
 *
 * <h2>Session-end cleanup order</h2>
 * <ol>
 *   <li>inbound lanes of the session are closed (no further processing);</li>
 *   <li>pending direct messages fail toward their senders (PEER_OFFLINE);</li>
 *   <li>transfers involving the session fail and the other party gets FILE_CANCEL;</li>
 *   <li>presence is marked dirty (one coalesced snapshot);</li>
 *   <li>SESSION_ENDED is sent best-effort, then transport/key state is released;</li>
 *   <li>the session's outbound window is dropped.</li>
 * </ol>
 */
public final class StreamCollabServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(StreamCollabServer.class.getName());

    private final ServerConfig config;
    private final TransportAdapter transport;
    private final String instanceId;
    private final SessionManager sessions;
    private final OutboundSender outbound;
    private final Router router;
    private final PresenceService presence;
    private final InboundDispatcher dispatcher;
    private final ControlServer control;
    private final ExecutorService laneExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "server-maintenance");
        t.setDaemon(true);
        return t;
    });

    public StreamCollabServer(ServerConfig config, AccountStore accounts, SSLContext ssl, TransportAdapter transport,
                              ServerClock clock) {
        this(config, accounts, new PasswordHasher(new SecureRandom()), ssl, transport, clock);
    }

    public StreamCollabServer(ServerConfig config, AccountStore accounts, PasswordHasher hasher, SSLContext ssl,
                              TransportAdapter transport, ServerClock clock) {
        SecureRandom random = new SecureRandom();
        this.config = config;
        this.transport = transport;
        byte[] id = new byte[9];
        random.nextBytes(id);
        this.instanceId = "srv_" + Base64.getUrlEncoder().withoutPadding().encodeToString(id);

        this.sessions = new SessionManager(clock, random, config.sessionLimits());
        this.outbound = new OutboundSender(transport, config.intValue("outbound_window_per_session"),
                config.intValue("outbound_queue_per_session"));
        // Slow-consumer policy: a client whose reliable outbound queue overflows is disconnected,
        // never silently skipped (it can reconnect; chat is not persistent, decision D12).
        outbound.setOverloadHandler(s -> sessions.expire(s.sessionId(), EndReason.SLOW_CONSUMER));
        ChatRouter chat = new ChatRouter(sessions, outbound, clock, config.chatLimits());
        FileRelay files = new FileRelay(sessions, outbound, clock, config.fileLimits());
        this.router = new Router(chat, files);
        this.presence = new PresenceService(sessions, outbound, clock, config.longValue("presence_coalesce_ms"),
                config.longValue("presence_refresh_ms"));
        this.dispatcher = new InboundDispatcher(sessions, router, presence, outbound, laneExecutor,
                config.intValue("inbound_lane_capacity"), config.intValue("inbound_max_lanes_per_session"));
        Authenticator authenticator = new Authenticator(accounts, hasher, clock, config.authLimits());
        this.control = new ControlServer(config, ssl, authenticator, sessions, transport, clock, instanceId, random);

        sessions.addListener(dispatcher);
        sessions.addListener(chat);
        sessions.addListener(files);
        sessions.addListener(presence);
        sessions.addListener(new SessionListener() {
            @Override
            public void onSessionEnded(Session session, EndReason reason) {
                releaseTransport(session, reason);
            }
        });
        sessions.addListener(outbound);
    }

    private void releaseTransport(Session session, EndReason reason) {
        if (!reason.notifyClient() || session.udpEndpoint() == null) {
            transport.closeSession(session, reason);
            return;
        }
        outbound.sendFinal(session, new Messages.SessionEnded(reason.name()))
                .toCompletableFuture()
                .orTimeout(1, TimeUnit.SECONDS)
                .whenComplete((ok, err) -> transport.closeSession(session, reason));
    }

    public void start() throws IOException {
        LOG.log(System.Logger.Level.INFO, "starting StreamCollab server {0}", instanceId);
        transport.start(dispatcher);
        presence.start();
        long interval = config.longValue("maintenance_interval_ms");
        maintenance.scheduleWithFixedDelay(this::maintain, interval, interval, TimeUnit.MILLISECONDS);
        control.start();
    }

    /** Periodic expiry work. Each step is isolated so one failure never stops the scheduler. */
    private void maintain() {
        try {
            sessions.sweep();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "session sweep failed", e);
        }
        try {
            router.chat().sweep();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "chat sweep failed", e);
        }
        try {
            router.files().sweep();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "file sweep failed", e);
        }
    }

    @Override
    public void close() {
        LOG.log(System.Logger.Level.INFO, "stopping server {0}", instanceId);
        control.close();
        sessions.shutdown();
        presence.stop();
        maintenance.shutdownNow();
        laneExecutor.shutdownNow();
        try {
            laneExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        transport.close();
    }

    public String instanceId() {
        return instanceId;
    }

    public int controlPort() {
        return control.localPort();
    }

    public SessionManager sessions() {
        return sessions;
    }

    public Router router() {
        return router;
    }

    public PresenceService presence() {
        return presence;
    }

    public InboundDispatcher dispatcher() {
        return dispatcher;
    }

    public OutboundSender outbound() {
        return outbound;
    }

    /** Runs one maintenance pass immediately (tests). */
    public void maintainNow() {
        maintain();
    }
}
