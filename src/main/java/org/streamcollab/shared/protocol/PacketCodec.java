package org.streamcollab.shared.protocol;

public class PacketCodec {
    public static byte[] encodeHeader(PacketHeader header) {
        if (header == null) {
            throw new IllegalArgumentException("Header cannot be null.");
        }
        return header.toBytes();
    }

    public static PacketHeader decodeHeader(byte[] datagram) {
        if (datagram == null || datagram.length < PacketHeader.HEADER_SIZE) {
            throw new IllegalArgumentException("Data is not long enough to contain PacketHeader.");
        }
        return PacketHeader.fromBytes(datagram);
    }
}
