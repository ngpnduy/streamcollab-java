package org.streamcollab.shared.transport.internal;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.Objects;

import org.streamcollab.shared.protocol.ProtocolLimits;

public class DatagramIo implements AutoCloseable {
    /** Test tools may decorate raw send/receive here. Authentication stays above this boundary. */
    @FunctionalInterface
    public interface Factory {
        DatagramIo create(DatagramSocket socket, int maxPayloadSize);
    }

    public record ReceivedDatagram(
        SocketAddress source,
        byte[] data
    ) {
        public ReceivedDatagram {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(data, "data");
            data = data.clone();
        }

        @Override
        public byte[] data() {
            return data.clone();
        }
    }

    public static final class OversizedDatagramException extends  IOException {
        public OversizedDatagramException(int limit) {
            super("Received datagram exceeds " + limit + "bytes.");
        }
    }

    private final DatagramSocket socket;
    private final int maxPayloadSize;

    public DatagramIo(
        DatagramSocket socket,
        int maxPayloadSize
    ) {
        this.socket = Objects.requireNonNull(socket, "socket");

        if (maxPayloadSize <= 0
            || maxPayloadSize > ProtocolLimits.MAX_UDP_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Invalid UDP payload limit.");
        }

        this.maxPayloadSize = maxPayloadSize;
    }

    public ReceivedDatagram receive() throws IOException {
        byte[] buffer = new byte[maxPayloadSize + 1];

        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

        socket.receive(packet);

        if (packet.getLength() > maxPayloadSize) {
            throw new OversizedDatagramException(maxPayloadSize);
        }

        byte[] exactData = Arrays.copyOfRange(
            packet.getData(),
            packet.getOffset(),
            packet.getOffset() + packet.getLength());

        return new ReceivedDatagram(packet.getSocketAddress(), exactData);
    }

    public void send(byte[] data, SocketAddress destination) throws IOException {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(destination, "destination");

        if (data.length > maxPayloadSize) {
            throw new IllegalArgumentException("Outgoing datagram exceeds configured limit.");
        }

        socket.send(new DatagramPacket(data, data.length, destination));
    }

    public boolean isClosed() { return socket.isClosed(); }

    public SocketAddress localAddress() {
        return socket.getLocalSocketAddress();
    }

    @Override
    public void close() {
        socket.close();
    }
}
