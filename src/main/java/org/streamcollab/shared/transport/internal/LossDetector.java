package org.streamcollab.shared.transport.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.ProtocolLimits;

public final class LossDetector {
    private static final int MAX_TRACKED_PACKETS = 4096;

    public enum Status {
        IN_FLIGHT,
        LOST
    }

    public record SentPacket(
        long packetNumber,
        PendingMessage message,
        int fragmentIndex,
        int wireBytes,
        long sentAtNanos
    ) {}

    public record AckedPacket(
        SentPacket packet,
        boolean wasInFlight
    ) {}

    private static final class Entry {
        private final SentPacket packet;
        private Status status = Status.IN_FLIGHT;

        Entry(SentPacket packet) {
            this.packet = packet;
        }
    }

    private final Map<Long, Entry> packets = new LinkedHashMap<>();

    private long highestRecoredPacketNumber = -1;
    private long inFlightBytes;

    public boolean canTrackAnotherPacket() {
        return packets.size() < MAX_TRACKED_PACKETS;
    }

    public void onPacketSent(
        long packetNumber,
        PendingMessage message,
        int fragmentIndex,
        int wireBytes,
        long sentAtNanos
    ) {
        Objects.requireNonNull(message, "message");

        if (!canTrackAnotherPacket()) {
            throw new IllegalStateException("Packet tracking capacity is exhausted.");
        }

        if (packetNumber < 0
            || packetNumber <= highestRecoredPacketNumber) {
            throw new IllegalArgumentException("Packet number must be new and increasing.");
        }

        if (fragmentIndex < 0
                || fragmentIndex >= message.segments().size()) {
            throw new IllegalArgumentException(
                "Invalid fragment index."
            );
        }

        if (message.isTerminal()) {
            throw new IllegalStateException(
                "Cannot send a terminal message."
            );
        }

        if (wireBytes <= 0
                || wireBytes > ProtocolLimits.MAX_UDP_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                "Invalid datagram size."
            );
        }

        SentPacket packet = new SentPacket(
            packetNumber,
            message,
            fragmentIndex,
            wireBytes,
            sentAtNanos
        );

        packets.put(packetNumber, new Entry(packet));
        highestRecoredPacketNumber = packetNumber;
        inFlightBytes += wireBytes;
    }

    public List<AckedPacket> acknowledge(AckFrame ack) {
        Objects.requireNonNull(ack, "ack");

        List<AckedPacket> result = new ArrayList<>();

        var iterator = packets.entrySet().iterator();

        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            SentPacket packet = entry.packet;

            if (!contains(ack, packet.packetNumber())) {
                continue;
            }

            boolean wasInFlight = entry.status == Status.IN_FLIGHT;

            if (wasInFlight) {
                inFlightBytes -= packet.wireBytes;
            }

            iterator.remove();
            result.add(new AckedPacket(packet, wasInFlight));
        }

        return List.copyOf(result);
    }

    public List<SentPacket> detectTimeouts(
        long nowNanos,
        long rtoNanos
    ) {
        if (rtoNanos <= 0) {
            throw new IllegalArgumentException("RTO must be positive.");
        }

        List<SentPacket> lost = new ArrayList<>();

        for (Entry entry: packets.values()) {
            if (entry.status == Status.IN_FLIGHT
                && nowNanos - entry.packet.sentAtNanos() >= rtoNanos) {
                entry.status = Status.LOST;
                inFlightBytes -= entry.packet.wireBytes();
                lost.add(entry.packet);
            }
        }

        return List.copyOf(lost);
    }

    public List<SentPacket> discardMessage(PendingMessage message) {
        List<SentPacket> abandonedInFlight = new ArrayList<>();

        var iterator = packets.entrySet().iterator();

        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();

            if (entry.packet.message() != message) {
                continue;
            }

            if (entry.status == Status.IN_FLIGHT) {
                inFlightBytes -= entry.packet.wireBytes();
                abandonedInFlight.add(entry.packet);
            }

            iterator.remove();
        }

        return List.copyOf(abandonedInFlight);
    }

    public int trackedPacketCount() {
        return packets.size();
    }

    public long inFlightBytes() {
        return inFlightBytes;
    }

    public void clear() {
        packets.clear();
        inFlightBytes = 0;
    }

    private static boolean contains(AckFrame ack, long packetNumber) {
        for (AckFrame.AckRange range : ack.ackRanges()) {
            if (packetNumber < range.start()) {
                return false;
            }

            if (packetNumber <= range.end()) {
                return true;
            }
        }

        return false;
    }
   
}
