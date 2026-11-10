package org.streamcollab.shared.protocol;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import org.streamcollab.shared.security.UdpSessionCrypto;

/** One wire session and one directional crypto context. The caller owns the crypto lifetime. */
public record AuthenticatedDatagrams(int wireId, UdpSessionCrypto crypto) {
    public byte[] seal(PacketHeader h, byte[] plaintext) {
        if (h.sessionId() != wireId || Short.toUnsignedInt(h.payLoadLength()) != plaintext.length)
            throw new IllegalArgumentException("Header does not match session or payload");
        byte[] aad = h.toBytes();
        try {
            byte[] encrypted = crypto.seal(h.packetNumber(), aad, plaintext);
            return ByteBuffer.allocate(aad.length + encrypted.length).put(aad).put(encrypted).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not seal datagram", e);
        }
    }

    public byte[] open(byte[] wire) throws GeneralSecurityException {
        var h = PacketHeader.fromBytes(wire);
        if (h.sessionId() != wireId || h.version() != 1 || h.flags() != 0 ||
                wire.length != PacketHeader.HEADER_SIZE + Short.toUnsignedInt(h.payLoadLength()) + ProtocolLimits.AUTH_TAG_SIZE)
            throw new GeneralSecurityException("Invalid authenticated envelope");
        return crypto.open(h.packetNumber(), Arrays.copyOf(wire, PacketHeader.HEADER_SIZE),
                Arrays.copyOfRange(wire, PacketHeader.HEADER_SIZE, wire.length));
    }

    public byte[] sealBinding(long number, byte[] plaintext) {
        return seal(new PacketHeader((byte)1, PacketType.CONTROL.getValue(), (byte)0, wireId,
                0, number, 0, (short)plaintext.length), plaintext);
    }

    public byte[] openBinding(byte[] wire) throws GeneralSecurityException {
        var h = PacketHeader.fromBytes(wire);
        if (h.packetType() != PacketType.CONTROL.getValue() || h.streamId() != 0 || h.streamSequence() != 0)
            throw new GeneralSecurityException("Expected a binding control datagram");
        return open(wire);
    }
}
