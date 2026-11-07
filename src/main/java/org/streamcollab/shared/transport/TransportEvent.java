package org.streamcollab.shared.transport;

public sealed interface TransportEvent permits
    TransportEvent.MessageReceived,
    TransportEvent.PeerTimedOut,
    TransportEvent.StreamClosed {
    record MessageReceived(
        String peerId,
        int streamId,
        String messageId,
        byte[] payload,
        ReliableTransport.StreamPurpose purpose
    ) implements TransportEvent {
        public MessageReceived(String peerId, int streamId, String messageId, byte[] payload) {
            this(peerId, streamId, messageId, payload, null);
        }
        public MessageReceived { payload = payload.clone(); }
        @Override public byte[] payload() { return payload.clone(); }
    }

    record PeerTimedOut(
        String peerId
    ) implements TransportEvent {}

    record StreamClosed(
        String peerId,
        int streamId,
        String reason
    ) implements TransportEvent {}
}
