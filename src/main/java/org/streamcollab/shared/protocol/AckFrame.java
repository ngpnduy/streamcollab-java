package org.streamcollab.shared.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

public record AckFrame(
    List<AckRange> ackRanges,
    int receiverCredit

) {
    private static final int FIXED_SIZE = Integer.BYTES * 2; // 8
    private static final int RANGE_SIZE = Long.BYTES * 2; // 16

    private static final int MAX_ACK_RANGES = 
        (ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
            - PacketHeader.HEADER_SIZE
            - ProtocolLimits.AUTH_TAG_SIZE
            - FIXED_SIZE
        ) / RANGE_SIZE;

    public AckFrame {
        ackRanges = List.copyOf(
            java.util.Objects.requireNonNull(ackRanges, "ackRanges")
        );

        if (receiverCredit < 0) {
            throw new IllegalArgumentException("Receiver credit must not be negative.");
        }

        if (ackRanges.size() > MAX_ACK_RANGES) {
            throw new IllegalArgumentException("Too many ACK ranges.");
        }

        long previousEnd = -1;

        for (AckRange range: ackRanges) {
            if (range.start() <= previousEnd) {
                throw new IllegalArgumentException("ACK ranges must be sorted and non-overlapping.");
            }

            previousEnd = range.end();
        }
    }

    public record AckRange(long start, long end) {
        public AckRange {
            if (start < 0 || end < start) {
                throw new IllegalArgumentException(
                    "Invalid ACK range."
                );
            }
        }
    }

    public byte[] toBytes() {
        int size = 4 + 4 + (ackRanges.size() * 16);
        ByteBuffer buffer = ByteBuffer.allocate(size);
        buffer.order(ByteOrder.BIG_ENDIAN);

        buffer.putInt(receiverCredit);
        buffer.putInt(ackRanges.size());

        for (AckRange range: ackRanges) {
            buffer.putLong(range.start());
            buffer.putLong(range.end());
        }

        return buffer.array();
    }

    public static AckFrame fromBytes(byte[] data) {
        if (data == null || data.length < FIXED_SIZE) {
            throw new IllegalArgumentException("ACK frame is too short.");
        }

        ByteBuffer buffer = ByteBuffer.wrap(data);
        buffer.order(ByteOrder.BIG_ENDIAN);

        int receiverCredit = buffer.getInt();
        int rangeCount = buffer.getInt();
        int remaining = buffer.remaining();

        if (rangeCount < 0 || rangeCount > MAX_ACK_RANGES) {
            throw new IllegalArgumentException("Invalid ACK range count.");
        }

        if (rangeCount > remaining / RANGE_SIZE) {
            throw new IllegalArgumentException("ACK range data is truncated");
        }

        if (remaining % RANGE_SIZE != 0
            || rangeCount != remaining / RANGE_SIZE) {
            throw new IllegalArgumentException("ACK frame length mismatch.");
        }

        if (receiverCredit < 0) {
            throw new IllegalArgumentException("Receiver credit must not be negative.");
        }

        List<AckRange> ranges = new ArrayList<>(rangeCount);
        for (int i = 0; i < rangeCount; i++) {
            ranges.add(new AckRange(buffer.getLong(), buffer.getLong()));
        }

        return new AckFrame(ranges, receiverCredit);
    }
}
