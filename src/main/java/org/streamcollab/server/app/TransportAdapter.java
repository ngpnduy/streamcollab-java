package org.streamcollab.server.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletionStage;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.OutboundPort;
import org.streamcollab.server.sessions.BindResult;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.Session;

/**
 * Integration seam between the server application and the shared UDP stack
 * ({@code shared.transport} by Member 1, {@code shared.security} by Member 3).
 *
 * <p>The adapter owns the UDP socket on {@code server_udp_port}, decrypts/authenticates packets,
 * runs reliability, decodes application messages with the shared codec and calls the
 * {@link InboundHandler}. In the other direction it implements {@link OutboundPort}.
 *
 * <h2>Rules the adapter must follow</h2>
 * <ol>
 *   <li>Only call the handler for packets that authenticated under the session's keys
 *       (installed by {@link #installSessionKeys}). Never pass unauthenticated data.</li>
 *   <li>The first application message of a session is UDP_BIND; pass it to
 *       {@link InboundHandler#onBind}. Reply to failures as the protocol specifies (or drop).</li>
 *   <li>Backpressure: for each stream, deliver at most {@code inbound_lane_capacity} messages
 *       whose returned stage has not completed. Grant new receiver credit as stages complete.
 *       This is how a slow recipient slows down the file sender.</li>
 *   <li>Report peer loss (retransmission budget exhausted) via {@link InboundHandler#onPeerTimedOut}.</li>
 * </ol>
 * Implementations are loaded by class name from {@code transport_adapter_class} and need a
 * public constructor taking {@link ServerConfig}.
 */
public interface TransportAdapter extends OutboundPort, AutoCloseable {

    /** Binds the UDP socket and starts receiving. */
    void start(InboundHandler handler) throws IOException;

    /**
     * Installs per-session UDP key material before LOGIN_OK is sent, so the client's first
     * packet can be authenticated. Key derivation/nonce rules belong to the security module.
     * The array is wiped by the caller after this returns; copy it if needed.
     */
    void installSessionKeys(Session session, byte[] keyMaterial);

    /** Releases transport and key state of an ended session ({@code close_peer} + {@code remove_session_keys}). */
    void closeSession(Session session, EndReason reason);

    /** The OS-assigned port when a real adapter is configured with port zero. */
    default int localPort(int configuredPort) { return configuredPort; }

    /** True if this adapter actually carries UDP traffic. */
    default boolean operational() {
        return true;
    }

    @Override
    void close();

    /** Callbacks from the transport into the server. Thread-safe; must not be called concurrently for one stream. */
    interface InboundHandler {
        /** UDP_BIND {session_id, nonce, proof} arriving from {@code source}. */
        BindResult onBind(String sessionId, InetSocketAddress source, String nonce, String proof);

        /**
         * Any other authenticated application message.
         *
         * @param streamId transport stream identifier (opaque); messages of one stream are processed in order
         * @return completes when the server has processed (admitted) the message; exceptionally with a
         *         {@link org.streamcollab.server.sessions.ServerException} if it was rejected
         */
        CompletionStage<Void> onMessage(String sessionId, InetSocketAddress source, String streamId,
                                        Messages.Inbound message);

        /** Transport gave up on the peer. */
        void onPeerTimedOut(String sessionId);
    }
}
