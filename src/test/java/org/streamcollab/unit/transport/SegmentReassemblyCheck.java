package org.streamcollab.unit.transport;

import java.util.Arrays;

import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.transport.internal.Reassembler;
import org.streamcollab.shared.transport.internal.Segmenter;

public final class SegmentReassemblyCheck {
    public static void main(String[] args) {

        // Always create exactly 3 segments with this setup
        byte[] original = new byte[
            ProtocolLimits.MAX_SEGMENT_DATA_BYTES * 2 + 17
        ];

        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) i;
        }

        var segments = Segmenter.segment("message-1", 0, original);
        var reassembler = new Reassembler();

        check(segments.size() == 3, "Message must have 3 segments.");
        System.out.println("PASS: segmentation");

        // receive last fragment first, then first fragment
        check(
            reassembler.accept(segments.get(2)) == Reassembler.AdmissionResult.ACCEPTED,
            "Fragment 2 must be accepted"
        );

        check(
            reassembler.accept(segments.get(0))
                == Reassembler.AdmissionResult.ACCEPTED,
            "Fragment 0 must be accepted."
        );

        // resend fragment 0
        check(
            reassembler.accept(segments.get(0))
                == Reassembler.AdmissionResult.DUPLICATE,
            "Duplicate fragment was not detected."
        );
        System.out.println("PASS: duplicate detection");

        // still missing fragment 1
        check(
            reassembler.pollCompletedInOrder().isEmpty(),
            "Incomplete message must not be delivered."
        );
        System.out.println("PASS: incomplete message is withheld");

        // Add missing segment
        check(
            reassembler.accept(segments.get(1))
                == Reassembler.AdmissionResult.ACCEPTED,
            "Fragment 1 must be accepted."
        );

        var completed = reassembler.pollCompletedInOrder()
            .orElseThrow(() ->
                new AssertionError("Complete message was not delivered.")
            );

        check(
            completed.messageId().equals("message-1"),
            "Message ID is incorrect."
        );

        check(
            Arrays.equals(original, completed.payload()),
            "Reassembled bytes differ from the original."
        );
        System.out.println("PASS: reordered fragments reassemble correctly");

        // Cannot deliver message twice
        check(
            reassembler.pollCompletedInOrder().isEmpty(),
            "Message was delivered twice."
        );

        // Fragment comes late after message delivered is also duplicate
        check(
            reassembler.accept(segments.get(1))
                == Reassembler.AdmissionResult.DUPLICATE,
            "Late duplicate was not detected."
        );

        check(
            reassembler.pollCompletedInOrder().isEmpty(),
            "Late duplicate caused another delivery."
        );
        System.out.println("PASS: no duplicate delivery");

        System.out.println("ALL CHECKS PASSED");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
