package org.streamcollab.shared.protocol;

import java.nio.*;
import java.nio.charset.*;
import org.streamcollab.shared.models.MessageSchemas.FileChunkBody;

/** Binary FILE_CHUNK on a file stream. */
public final class FileChunkCodec {
    private FileChunkCodec() {}

    public record Chunk(FileChunkBody metadata, byte[] data) {
        public Chunk {
            validate(metadata, data.length);
            data = data.clone();
        }
        @Override public byte[] data() { return data.clone(); }
    }

    static void validate(FileChunkBody m, int length) {
        if (m == null || m.transferId() == null || m.transferId().isBlank()
                || m.transferId().getBytes(StandardCharsets.UTF_8).length > 128
                || !StandardCharsets.UTF_8.newEncoder().canEncode(m.transferId())
                || m.chunkIndex() < 0 || m.offset() < 0 || length < 1
                || length > ProtocolLimits.MAX_FILE_CHUNK_SIZE
                || m.offset() > ProtocolLimits.MAX_FILE_SIZE_BYTES - length)
            throw new IllegalArgumentException("Invalid file chunk");
    }

    public static byte[] encode(FileChunkBody metadata, byte[] data) {
        validate(metadata, data.length);
        byte[] id = metadata.transferId().getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(19 + id.length + data.length)
            .put((byte)1).putShort((short)id.length).put(id).putLong(metadata.chunkIndex())
            .putLong(metadata.offset()).put(data).array();
    }

    public static Chunk decode(byte[] bytes) {
        if (bytes.length < 21 || bytes.length > ProtocolLimits.MAX_APP_MESSAGE_BYTES)
            throw new IllegalArgumentException("Invalid file envelope length");
        var b = ByteBuffer.wrap(bytes);
        if (b.get() != 1) throw new IllegalArgumentException("Unsupported file envelope");
        int n = Short.toUnsignedInt(b.getShort());
        if (n < 1 || n > 128 || b.remaining() <= n + 16)
            throw new IllegalArgumentException("Invalid transfer ID length");
        try {
            String id = StandardCharsets.UTF_8.newDecoder().decode(b.slice(b.position(), n)).toString();
            b.position(b.position() + n);
            var metadata = new FileChunkBody(id, b.getLong(), b.getLong());
            byte[] data = new byte[b.remaining()];
            b.get(data);
            return new Chunk(metadata, data);
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid transfer ID encoding", e);
        }
    }
}
