package org.streamcollab.shared.transport;

import java.time.Instant;
import java.util.concurrent.CompletionStage;

public interface ReliableTransport {
    enum StreamPurpose { CONTROL, CHAT, FILE }

    enum DeliveryStatus { PEER_RECEIVED }

    record SendReceipt(String messageId, DeliveryStatus status) {}

    /**
     * Open a new stream for a specific purpose.
     * Return StreamId (use type int as in the structure of PacketHeader)
     * 
     * @param peerId Network peer ID
     * @param purpose Purpose of using stream (CONTROL, CHAT, FILE)
     * @return StreamId
     */
    CompletionStage<Integer> openStream(
        String peerId,
        StreamPurpose purpose
    );

    /**
     * Send message asynchronously
     * This call only completes when destination peer return transport ACK, or throw exception
     * (typed error) in case of failure (instead of throwing many errors independently for a single task)
     * 
     * @param perrId Destination network peer ID
     * @param streamId Using thread
     * @param messageId Identify app message that is kept unchanged when retry
     * @param payload encoded payload byte array
     * @param deadline Deadline for sending before Timeout
     * @return Asynchronous block containing SendReceipt
     */
    CompletionStage<SendReceipt> send(
        String peerId,
        int streamId,
        String messageId,
        byte[] payload,
        Instant deadline
    );

    /**
     * Read asynchronous network event from transport layer
     * Ensure caller isn't blocked from UI bridge and peer state owner task while waiting
     * 
     * @return Asynchronous block containing the next TransportEvent
     */
    CompletionStage<TransportEvent> receive();

    /**
     * Close a specific thread
     * 
     * @param peerId Destination peer ID
     * @param streamId ID of thread needs closing
     */
    CompletionStage<Void> closeStream(String peerId, int streamId);

    /**
     * Close all connection to a peer with specific reason
     * 
     * @param peerId Destination peer ID
     * @param reason Reason for disconnecting
     */
    CompletionStage<Void> closePeer(String peerId, String reason);
     
}
