package org.streamcollab.server.routing;

import java.util.concurrent.CompletionStage;
import org.streamcollab.server.sessions.Session;

/**
 * Integration seam to the shared reliable UDP transport (Member 1) and security layer
 * (Member 3). The server never touches sockets or ciphers directly.
 *
 * <p>Contract (mirrors {@code send(peer_id, stream_id, message_id, payload, deadline)}):
 * <ul>
 *   <li>Encode {@code message}, select/open the transport stream for {@code stream} on the
 *       session's bound peer, encrypt and send.</li>
 *   <li>The returned stage completes normally when the client's transport acknowledged the
 *       message (PEER_RECEIVED), or exceptionally exactly once on failure/deadline.</li>
 *   <li>Must not block the caller. Must not mutate {@link Messages.FileChunk#data()}.</li>
 * </ul>
 */
public interface OutboundPort {
    /** Release a locally opened stream after its pending sends finish. */
    default void finishStream(Session target, StreamKey stream) {}

    CompletionStage<Void> send(Session target, StreamKey stream, Messages.Outbound message);
}
