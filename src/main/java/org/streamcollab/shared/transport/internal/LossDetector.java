package org.streamcollab.shared.transport.internal;

import org.streamcollab.shared.transport.TransportFeedback;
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

    private TransportFeedback feedback = (now, flight) -> 0;
    private long receivedAt;
    private double smoothed, deviation;
    private long rto = 1_000_000_000L;

    void feedback(TransportFeedback listener) { feedback = listener; }
    void receivedAt(long now) { receivedAt = now; }
    long rtoNanos() { return rto; }

    void reportDiscardedWrite(long number, int bytes, long sentAt) {
        var packet = new TransportFeedback.Packet(number, bytes, sentAt);
        feedback.sent(packet);
        feedback.discarded(packet);
    }

    private static TransportFeedback.Packet metadata(SentPacket packet) {
        return new TransportFeedback.Packet(packet.packetNumber(),
            packet.wireBytes(), packet.sentAtNanos());
    }

    private void sample(long nanos) {
        if (nanos <= 0) return;
        if (smoothed == 0) {
            smoothed = nanos;
            deviation = nanos / 2.0;
        } else {
            deviation += (Math.abs(smoothed - nanos) - deviation) / 4.0;
            smoothed += (nanos - smoothed) / 8.0;
        }
        rto = Math.clamp((long)(smoothed + 4 * deviation), 200_000_000L, 5_000_000_000L);
    }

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
        feedback.sent(metadata(packet));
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

        SentPacket latest = null;
        for (var acknowledged : result) {
            var packet = acknowledged.packet();
            feedback.acknowledged(metadata(packet), receivedAt, !acknowledged.wasInFlight());
            if (acknowledged.wasInFlight()) latest = packet;
        }
        if (latest != null) sample(receivedAt - latest.sentAtNanos());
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
                feedback.timedOut(metadata(entry.packet));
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
                feedback.discarded(metadata(entry.packet));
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
        feedback.pathReset();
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
