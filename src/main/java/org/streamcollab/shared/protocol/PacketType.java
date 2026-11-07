package org.streamcollab.shared.protocol;

public enum PacketType {
    DATA((byte) 1),
    ACK((byte) 2),
    HEARTBEAT((byte) 3),
    CONTROL((byte) 4);

    private final byte value;

    PacketType(byte value) {
        this.value = value;
    }

    public byte getValue() {
        return value;
    }

    public static PacketType fromByte(byte b) {
        for (PacketType type : values()) {
            if (type.value == b) {
                return type;
            }
        }
        throw new IllegalArgumentException("Packet type is invalid or not supported: " + b);
    }
}
