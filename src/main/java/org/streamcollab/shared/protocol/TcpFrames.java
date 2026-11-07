package org.streamcollab.shared.protocol;

import java.io.*;

/** Length-prefixed application frames on an already established TLS stream. */
public final class TcpFrames {
    private TcpFrames() {}

    public static byte[] read(InputStream input) throws IOException {
        var stream = new DataInputStream(input);
        int length = stream.readInt();
        validate(length);
        byte[] bytes = new byte[length];
        stream.readFully(bytes);
        return bytes;
    }

    public static void write(OutputStream output, byte[] bytes) throws IOException {
        validate(bytes.length);
        var stream = new DataOutputStream(output);
        stream.writeInt(bytes.length);
        stream.write(bytes);
    }

    private static void validate(int length) throws IOException {
        if (length < 1 || length > ProtocolLimits.MAX_APP_MESSAGE_BYTES)
            throw new IOException("Invalid TLS frame length");
    }
}
