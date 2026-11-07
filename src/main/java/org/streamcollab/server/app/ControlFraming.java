package org.streamcollab.server.app;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Framing for the TCP/TLS control channel.
 *
 * <pre>
 * frame = length:uint32 (big-endian, 1..max_frame_bytes) || payload: UTF-8 JSON object
 * </pre>
 *
 * Length is validated before allocation, so a hostile peer cannot make the server allocate more
 * than {@code maxFrameBytes}. Invalid UTF-8 is rejected, not replaced.
 */
public final class ControlFraming {
    public static final int DEFAULT_MAX_FRAME_BYTES = 64 * 1024;

    private ControlFraming() {
    }

    /** Malformed or oversized frame; the connection must be closed. */
    public static final class FramingException extends IOException {
        private static final long serialVersionUID = 1L;

        public FramingException(String message) {
            super(message);
        }
    }

    /**
     * Reads one frame.
     *
     * @return the decoded JSON text, or null on clean end-of-stream before a length prefix
     */
    public static String readFrame(InputStream in, int maxFrameBytes) throws IOException {
        DataInputStream din = in instanceof DataInputStream d ? d : new DataInputStream(in);
        byte[] lenBytes = new byte[4];
        int first = din.read();
        if (first < 0) {
            return null;
        }
        lenBytes[0] = (byte) first;
        din.readFully(lenBytes, 1, 3);
        long len = Integer.toUnsignedLong(ByteBuffer.wrap(lenBytes).order(ByteOrder.BIG_ENDIAN).getInt());
        if (len == 0 || len > maxFrameBytes) {
            throw new FramingException("frame length " + len + " outside 1.." + maxFrameBytes);
        }
        byte[] payload = new byte[(int) len];
        try {
            din.readFully(payload);
        } catch (EOFException e) {
            throw new FramingException("truncated frame");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException e) {
            throw new FramingException("frame is not valid UTF-8");
        }
    }

    public static void writeFrame(OutputStream out, String json, int maxFrameBytes) throws IOException {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        if (payload.length == 0 || payload.length > maxFrameBytes) {
            throw new FramingException("outgoing frame too large: " + payload.length);
        }
        byte[] frame = ByteBuffer.allocate(4 + payload.length).order(ByteOrder.BIG_ENDIAN)
                .putInt(payload.length).put(payload).array();
        out.write(frame);
        out.flush();
    }

    /** Convenience: writes {@code {type, request_id?, body}}. */
    public static void writeMessage(OutputStream out, String type, String requestId, Map<String, Object> body,
                                    int maxFrameBytes) throws IOException {
        Map<String, Object> env = requestId == null
                ? Json.obj("type", type, "body", body)
                : Json.obj("type", type, "request_id", requestId, "body", body);
        writeFrame(out, Json.write(env), maxFrameBytes);
    }
}
