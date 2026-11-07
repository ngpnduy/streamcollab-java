package org.streamcollab.unit.transport;

import java.util.List;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.AckFrame.AckRange;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.transport.internal.AckTracker;
import org.streamcollab.shared.transport.internal.PacketNumberAllocator;

public final class AckTrackerCheck {
    public static void main(String[] args) {
        testRangesAndSnapshots();
        testBoundedHistory();
        testPacketNumbers();

        System.out.println("ALL CHECKS PASSED");
    }

    private static void testRangesAndSnapshots() {
        AckTracker tracker = new AckTracker();

        check(tracker.snapshot().isEmpty(), "Unexpected initial ACK.");

        tracker.markReceived(10);
        tracker.markReceived(12);
        tracker.markReceived(11);
        tracker.markReceived(15);

        check(
            tracker.getAckRanges().equals(List.of(
                new AckRange(10, 12),
                new AckRange(15, 15)
            )),
            "ACK ranges were not merged correctly."
        );

        var oldSnapshot = tracker.snapshot().orElseThrow();

        // Receiving additional packets while an old ACK is pending transmission
        tracker.markReceived(16);
        tracker.onAckSent(oldSnapshot);

        check(
            tracker.hasPendingAck(),
            "Old ACK completion erased a newer ACK request."
        );

        var latest = tracker.snapshot().orElseThrow();

        check(
            latest.frame().ackRanges().equals(List.of(
                new AckRange(10, 12),
                new AckRange(15, 16)
            )),
            "Latest ACK does not include new packet."
        );

        tracker.onAckSent(latest);

        check(!tracker.hasPendingAck(), "ACK state was not cleared.");

        // Duplicate packets require an ACK response.
        tracker.markReceived(16);

        check(
            tracker.hasPendingAck(),
            "Duplicate packet did not request another ACK."
        );

        tracker.onAckSent(tracker.snapshot().orElseThrow());

        // Changing credits also requires a new notification.
        tracker.updateReceiverCredit(20);

        var creditSnapshot = tracker.snapshot().orElseThrow();

        check(
            creditSnapshot.frame().receiverCredit() == 20,
            "Credit update was lost."
        );

        // The ACK codec must be able to read back the frame that was generated.
        AckFrame decoded = AckFrame.fromBytes(
            creditSnapshot.frame().toBytes()
        );

        check(
            decoded.equals(creditSnapshot.frame()),
            "ACK frame round-trip mismatch."
        );

        System.out.println("PASS: ranges and ACK snapshots");
    }

    private static void testBoundedHistory() {
        AckTracker tracker = new AckTracker();

        // packets are 1 number away from each other to create many discrete ranges
        for (long i = 0; i < 5000; i++) {
            tracker.markReceived(i * 2);
        }

        check(
            tracker.trackedPacketCount() <= 4096,
            "ACK history exceeded its limit."
        );

        var snapshot = tracker.snapshot().orElseThrow();

        check(
            snapshot.frame().ackRanges().size()
                <= AckFrame.MAX_ACK_RANGES,
            "Too many ranges in ACK frame."
        );

        int datagramBytes =
            PacketHeader.HEADER_SIZE
                + snapshot.frame().toBytes().length
                + ProtocolLimits.AUTH_TAG_SIZE;

        check(
            datagramBytes <= ProtocolLimits.MAX_UDP_PAYLOAD_BYTES,
            "ACK datagram exceeds configured size."
        );

        System.out.println("PASS: bounded ACK history and datagram size");
    }

    private static void testPacketNumbers() {
        PacketNumberAllocator numbers = new PacketNumberAllocator();

        check(numbers.allocate() == 0, "Wrong first packet number.");
        check(numbers.allocate() == 1, "Wrong second packet number.");
        check(numbers.allocate() == 2, "Wrong third packet number.");

        PacketNumberAllocator last =
            new PacketNumberAllocator(Long.MAX_VALUE);

        check(
            last.allocate() == Long.MAX_VALUE,
            "Wrong final packet number."
        );

        boolean rejected = false;

        try {
            last.allocate();
        } catch (IllegalStateException expected) {
            rejected = true;
        }

        check(rejected, "Packet number wrapped after exhaustion.");

        System.out.println("PASS: packet number allocation");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}