package org.streamcollab.shared.transport.internal;

import java.io.IOException;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import org.streamcollab.shared.protocol.*;

/** One blocking reader per UDP endpoint. The endpoint owner closes its socket. */
public final class UdpReceiveWorker {
    @FunctionalInterface public interface Opener {
        // Verify the header as AAD, authenticate ciphertext and check replay before returning.
        byte[] open(byte[] datagram) throws GeneralSecurityException;
    }

    public record Route(PeerLoop loop, Opener opener) {}

    @FunctionalInterface public interface Routes {
        // Look up an already-bound endpoint/session pair. Return null if unknown.
        Route find(SocketAddress source, int sessionId);
    }

    private final DatagramIo io;
    private final Routes routes;

    public UdpReceiveWorker(DatagramIo io, Routes routes) {
        this.io = java.util.Objects.requireNonNull(io);
        this.routes = java.util.Objects.requireNonNull(routes);
    }

    public void run() throws IOException {
        while (!io.isClosed()) {
            try {
                route(io.receive());
            } catch (DatagramIo.OversizedDatagramException | SocketTimeoutException ignored) {
                // A single drop or socket timeout must not stop the reader.
            } catch (java.net.SocketException e) {
                if (!io.isClosed()) throw e;
            }
        }
    }

    public boolean route(DatagramIo.ReceivedDatagram input) {
        byte[] wire = input.data();
        int overhead = PacketHeader.HEADER_SIZE + ProtocolLimits.AUTH_TAG_SIZE;
        if (wire.length < overhead || wire.length > ProtocolLimits.MAX_UDP_PAYLOAD_BYTES)
            return false;
        var header = PacketHeader.fromBytes(wire);
        int size = Short.toUnsignedInt(header.payLoadLength());
        if (header.version() != 1 || header.flags() != 0 || header.packetNumber() < 0
                || wire.length != overhead + size) return false;
        boolean data = header.packetType() == PacketType.DATA.getValue();
        boolean ack = header.packetType() == PacketType.ACK.getValue();
        if (!(data || ack)) return false;
        if (data && (header.streamId() <= 0 || header.streamSequence() < 0)) return false;
        if (ack && (header.streamId() != 0 || header.streamSequence() != 0)) return false;

        Route route = routes.find(input.source(), header.sessionId());
        if (route == null) return false;
        try {
            byte[] plaintext = route.opener().open(wire);
            if (plaintext == null || plaintext.length != size) return false;
            if (ack) return route.loop().offerAck(header.packetNumber(), AckFrame.fromBytes(plaintext));
            var segment = SegmentCodec.decode(plaintext);
            if (segment.streamSequence() != header.streamSequence()) return false;
            return route.loop().offerData(header, segment);
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            return false;
        }
    }
}
