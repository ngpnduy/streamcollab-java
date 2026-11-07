package org.streamcollab.shared.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class SegmentCodec {
    // not include messageId and data
    private static final int FIXED_METADATA_BYTES = Short.BYTES + Long.BYTES + Integer.BYTES * 3;

    private SegmentCodec() {}

    public static byte[] encode(MessageSegment segment) {
        Objects.requireNonNull(segment, "segment");

        byte[] messageId = encodeUtf8(segment.messageId());
        byte[] data = segment.data();

        if (messageId.length == 0
            || messageId.length > ProtocolLimits.MAX_MESSAGE_ID_BYTES
        ) {
            throw new IllegalArgumentException("Invalid messageId length.");
        }

        int size = FIXED_METADATA_BYTES + messageId.length + data.length;

        if (size > ProtocolLimits.MAX_PACKET_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException("Encoded segment exceeds packet plaintext limit.");
        }

        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);

        buffer.putShort((short) messageId.length);
        buffer.put(messageId);
        buffer.putLong(segment.firstSequence());
        buffer.putInt(segment.fragmentIndex());
        buffer.putInt(segment.fragmentCount());
        buffer.putInt(segment.totalMessageBytes());
        buffer.put(data);

        return buffer.array();
    }

    public static MessageSegment decode(byte[] plaintext) {
        Objects.requireNonNull(plaintext, "plaintext");

        if (plaintext.length < FIXED_METADATA_BYTES
                || plaintext.length
                    > ProtocolLimits.MAX_PACKET_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException(
                "Invalid encoded segment length."
            );
        }

        ByteBuffer buffer = ByteBuffer.wrap(plaintext)
            .order(ByteOrder.BIG_ENDIAN);

        int messageIdLength =
            Short.toUnsignedInt(buffer.getShort());

        if (messageIdLength == 0
                || messageIdLength > ProtocolLimits.MAX_MESSAGE_ID_BYTES) {
            throw new IllegalArgumentException("Invalid messageId length.");
        }

        int remainingMetadataBytes =
            Long.BYTES + Integer.BYTES * 3;

        if (buffer.remaining()
                < messageIdLength + remainingMetadataBytes) {
            throw new IllegalArgumentException(
                "Truncated segment metadata."
            );
        }

        byte[] messageIdBytes = new byte[messageIdLength];
        buffer.get(messageIdBytes);

        String messageId = decodeUtf8(messageIdBytes);

        long firstSequence = buffer.getLong();
        int fragmentIndex = buffer.getInt();
        int fragmentCount = buffer.getInt();
        int totalBytes = buffer.getInt();

        byte[] data = new byte[buffer.remaining()];
        buffer.get(data);

        return new MessageSegment(
            messageId,
            firstSequence,
            fragmentIndex,
            fragmentCount,
            totalBytes,
            data
        );
    }

    private static byte[] encodeUtf8(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(java.nio.CharBuffer.wrap(value));

            byte[] result = new byte[encoded.remaining()];
            encoded.get(result);
            return result;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                "messageId contains invalid Unicode.", e
            );
        }
    }

    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                "messageId contains invalid UTF-8.", e
            );
        }
    }
}
