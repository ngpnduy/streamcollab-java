package org.streamcollab.client.files;

import java.util.concurrent.CompletionStage;
import org.streamcollab.shared.models.AppMessage;

/** Adapter owns stream allocation/routing; completion means immediate-peer ACK only.
 * Implementations must bound their queues. Incoming events are routed by the agent,
 * never by a second consumer of ReliableTransport.receive(). */
public interface FilePort {
    CompletionStage<Void> control(String transferId, String recipientId, AppMessage message);
    CompletionStage<Void> chunk(String transferId, byte[] encodedChunk);
    void close(String transferId);
}
