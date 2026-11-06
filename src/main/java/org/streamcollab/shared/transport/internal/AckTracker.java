package org.streamcollab.shared.transport.internal;

import org.streamcollab.shared.protocol.AckFrame.AckRange;
import java.util.ArrayList;
import java.util.List;

public class AckTracker {
    private final List<AckRange> receivedRanges = new ArrayList<>();
    private int currentCredit = 1024; // Dummy credit initial

    public void markReceived(long packetNumber) {

    }

    public List<AckRange> getAckRanges() {
        return new ArrayList<>(receivedRanges);
    }

    public int getReceiverCredit() {
        return currentCredit;
    }
}
