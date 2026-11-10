package org.streamcollab.client.app;

import org.streamcollab.client.connection.*;
import org.streamcollab.shared.transport.ReliableTransport;

/** Member 2's server-specific login/binding contract; no wire handshake is invented here. */
public interface ClientSessionProvider {
    interface Identity extends AuthenticatedSession {
        String userId();
        default java.time.Duration heartbeatInterval(java.time.Duration fallback) { return fallback; }
        default java.time.Duration sessionTimeout(java.time.Duration fallback) { return fallback; }
    }
    interface Binding extends BoundUdpSession {
        String peerId();
        ReliableTransport transport();
    }

    /** Called only after certificate and hostname verification by the TLS factory. */
    Identity authenticate(ServerEndpoint endpoint, VerifiedControlChannel channel,
                          LoginCredentials credentials) throws Exception;

    /** Return only after the server has authenticated this UDP endpoint/session. */
    Binding bind(ServerEndpoint endpoint, VerifiedControlChannel channel, Identity identity) throws Exception;
}
