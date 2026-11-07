package org.streamcollab.shared.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public record PacketHeader(
    byte version,
    byte packetType,
    byte flags,
    int sessionId,
    int streamId,
    long packetNumber,
    long streamSequence,
    short payLoadLength
) {
    // 1 + 1 + 1 + 4 + 4 + 8 + 8 + 2 = 29
    public static final int HEADER_SIZE = 29;

    public static final int MAX_PAYLOAD_LENGTH = ProtocolLimits.MAX_PACKET_PLAINTEXT_BYTES;

    public byte[] toBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_SIZE);
        buffer.order(ByteOrder.BIG_ENDIAN);

        buffer.put(version);
        buffer.put(packetType);
        buffer.put(flags);
        buffer.putInt(sessionId);
        buffer.putInt(streamId);
        buffer.putLong(packetNumber);
        buffer.putLong(streamSequence);
        buffer.putShort(payLoadLength);

        return buffer.array();
    }

    public static PacketHeader fromBytes(byte[] data) {
        if (data == null || data.length < HEADER_SIZE) {
            throw new IllegalArgumentException("Data is not long enough to contain PacketHeader.");
        }

        ByteBuffer buffer = ByteBuffer.wrap(data);
        buffer.order(ByteOrder.BIG_ENDIAN);

        return new PacketHeader(
            buffer.get(),
            buffer.get(),
            buffer.get(),
            buffer.getInt(),
            buffer.getInt(),
            buffer.getLong(),
            buffer.getLong(),
            buffer.getShort()
        );
    }
}
