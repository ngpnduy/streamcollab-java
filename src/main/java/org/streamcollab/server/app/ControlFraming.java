package org.streamcollab.server.app;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.protocol.TcpFrames;

/**
 * TLS control-channel framing, built on the shared {@link TcpFrames} (decision D13: one framing
 * implementation for client and server).
 *
 * <pre>
 * frame = length:uint32 (big-endian, 1..65536) || payload: UTF-8 JSON object
 * </pre>
 *
 * This wrapper adds what the server needs on top: a clean end-of-stream is reported as
 * {@code null}, malformed/oversized/truncated frames become {@link FramingException}, an optional
 * lower size limit, and strict UTF-8 decoding (invalid bytes are rejected, not replaced).
 * {@code TcpFrames} validates the length before allocating.
 */
public final class ControlFraming {
    public static final int DEFAULT_MAX_FRAME_BYTES = ProtocolLimits.MAX_APP_MESSAGE_BYTES;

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
        int first = in.read();
        if (first < 0) {
            return null;
        }
        byte[] payload;
        try {
            payload = TcpFrames.read(new SequenceInputStream(new ByteArrayInputStream(new byte[] {(byte) first}), in));
        } catch (EOFException e) {
            throw new FramingException("truncated frame");
        } catch (IOException e) {
            if (e.getClass() == IOException.class) { // TcpFrames: invalid length
                throw new FramingException("frame length outside 1.." + ProtocolLimits.MAX_APP_MESSAGE_BYTES);
            }
            throw e;
        }
        if (payload.length > maxFrameBytes) {
            throw new FramingException("frame length " + payload.length + " exceeds " + maxFrameBytes);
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
        TcpFrames.write(out, payload);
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
