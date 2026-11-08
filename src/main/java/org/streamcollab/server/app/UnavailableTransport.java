package org.streamcollab.server.app;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;

/**
 * Placeholder used when no {@code transport_adapter_class} is configured (the shared UDP
 * transport is not merged yet). The TLS handshake and login still work, so steps 2-3 can be
 * demonstrated; sessions then expire with BIND_TIMEOUT because no UDP_BIND can arrive.
 * It does not pretend to deliver anything: every send fails.
 */
public final class UnavailableTransport implements TransportAdapter {
    private static final System.Logger LOG = System.getLogger(UnavailableTransport.class.getName());

    public UnavailableTransport(ServerConfig config) {
    }

    @Override
    public void start(InboundHandler handler) {
        LOG.log(System.Logger.Level.WARNING, "No transport_adapter_class configured: UDP is DISABLED. "
                + "TLS login works; sessions will expire after udp_bind_timeout_ms.");
    }

    @Override
    public CompletionStage<Void> send(Session target, StreamKey stream, Messages.Outbound message) {
        return CompletableFuture.failedFuture(new ServerException(ErrorCode.IO_ERROR, "UDP transport unavailable"));
    }

    @Override
    public void installSessionKeys(Session session, byte[] keyMaterial) {
    }

    @Override
    public void closeSession(Session session, EndReason reason) {
    }

    @Override
    public boolean operational() {
        return false;
    }

    @Override
    public void close() {
    }
}
