package org.streamcollab.shared.transport.internal;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketAddress;

public class DatagramIo {
    private final DatagramSocket socket;
    private final int maxPayloadSize;

    public DatagramIo(DatagramSocket socket, int maxPayloadSize) {
        this.socket = socket;
        this.maxPayloadSize = maxPayloadSize;
    }

    public DatagramPacket receive() throws IOException {
        byte[] buffer = new byte[maxPayloadSize];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        socket.receive(packet);
        return packet;
    }

    public void send(byte[] data, SocketAddress destination) throws IOException {
        DatagramPacket packet = new DatagramPacket(data, data.length, destination);
        socket.send(packet);
    }
}
