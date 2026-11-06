package org.streamcollab.shared.transport;

import org.streamcollab.shared.protocol.ProtocolLimits;

public record TransportConfig(
    int maxUdpPayloadBytes,
    int maxSendQueuePackets,
    int maxReceiveQueuePackets,
    int initialReceiverCredit,
    long initialRttMs,
    long minRtoMs,
    long maxRtoMs,
    int maxRetries
) {
    public static TransportConfig defaultConfig() {
        return new TransportConfig(
            ProtocolLimits.MAX_UDP_PAYLOAD_BYTES,
            ProtocolLimits.MAX_QUEUE_PACKETS,
            ProtocolLimits.MAX_QUEUE_PACKETS,
            ProtocolLimits.MAX_QUEUE_PACKETS,
            500,
            200,
            5000,
            10
        );
    }
}
