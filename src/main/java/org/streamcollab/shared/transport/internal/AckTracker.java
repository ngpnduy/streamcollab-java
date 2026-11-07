package org.streamcollab.shared.transport.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.AckFrame.AckRange;

public final class AckTracker {
    private static final int MAX_TRACKED_PACKET_NUMBERS = 4096;


    public record AckSnapshot(
        long revision,
        AckFrame frame
    ) {}

    private final TreeSet<Long> received = new TreeSet<>();

    private int receiverCredit;

    private long revision;
    private long sentRevision;

    public void markReceived(long packetNumber) {
        if (packetNumber < 0) {
            throw new IllegalArgumentException("Packet number must not be negative.");
        }

        received.add(packetNumber);

        while (received.size() > MAX_TRACKED_PACKET_NUMBERS) {
            received.pollFirst();
        }

        revision = Math.incrementExact(revision);
    }

    public void updateReceiverCredit(int credit) {
        if (credit < 0) {
            throw new IllegalArgumentException("Receiver credit must not be negative.");
        }

        if (credit != receiverCredit) {
            receiverCredit = credit;
            revision = Math.incrementExact(revision);
        }
    }

    void requestRefresh() {
        revision = Math.incrementExact(revision);
    }

    public int getReceiverCredit() {
        return receiverCredit;
    }

    public boolean hasPendingAck() {
        return revision > sentRevision;
    }

    public Optional<AckSnapshot> snapshot() {
        if (!hasPendingAck()) {
            return Optional.empty();
        }

        return Optional.of(new AckSnapshot(
            revision,
            new AckFrame(getAckRanges(), receiverCredit)
        ));
    }

    public void onAckSent(AckSnapshot snapshot) {
        if (snapshot.revision() <= 0
            || snapshot.revision() > revision) {
            throw new IllegalArgumentException("Invalid ACK snapshot revision.");
        }

        sentRevision = Math.max(
            sentRevision,
            snapshot.revision()
        );
    }

    public List<AckRange> getAckRanges() {
        if (received.isEmpty()) {
            return List.of();
        }

        List<AckRange> ranges = new ArrayList<>();

        long start = -1;
        long end = -1;

        for (long packetNumber : received) {
            if (start < 0) {
                start = packetNumber;
                end = packetNumber;
                continue;
            }

            boolean adjacent = end != Long.MAX_VALUE && packetNumber == end + 1;

            if (adjacent) {
                end = packetNumber;
            }
            else {
                ranges.add(new AckRange(start, end));
                start = packetNumber;
                end = packetNumber;
            }
        }

        ranges.add(new AckRange(start, end));

        int from = Math.max(0, ranges.size() - AckFrame.MAX_ACK_RANGES);

        return List.copyOf(ranges.subList(from, ranges.size()));
    }

    public int trackedPacketCount() {
        return received.size();
    }
}
