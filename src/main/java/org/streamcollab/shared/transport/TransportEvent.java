package org.streamcollab.shared.transport;

public sealed interface TransportEvent permits
    TransportEvent.MessageReceived,
    TransportEvent.PeerTimedOut,
    TransportEvent.StreamClosed {
    record MessageReceived(
        String peerId,
        int streamId,
        String messageId,
        byte[] payload
    ) implements TransportEvent {}

    record PeerTimedOut(
        String peerId
    ) implements TransportEvent {}

    record StreamClosed(
        String peerId,
        int streamId,
        String reason
    ) implements TransportEvent {}
}
