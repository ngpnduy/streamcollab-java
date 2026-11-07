package org.streamcollab.shared.transport.internal;

public final class PacketNumberAllocator {
    private long next;
    private boolean exhausted;

    public PacketNumberAllocator() {
        this(0);
    }

    public PacketNumberAllocator(long firstPacketNumber) {
        if (firstPacketNumber < 0) {
            throw new IllegalArgumentException("Initial packet number must not be negative.");
        }

        this.next = firstPacketNumber;
    }

    public long allocate() {
        if (exhausted) {
            throw new IllegalStateException("Packet number space exhausted; replace session.");
        }

        long allocated = next;

        if (next == Long.MAX_VALUE) {
            exhausted = true;
        }
        else {
            next++;
        }

        return allocated;
    }
}
