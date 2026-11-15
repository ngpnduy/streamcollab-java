package org.streamcollab.shared.transport;

/** One controller per authenticated peer. Callbacks are serialized on its peer loop. */
public interface TransportFeedback {
    record Packet(long number, int wireBytes, long sentAtNanos) {}
    int allowedBytes(long nowNanos, long inFlightBytes);
    default void sent(Packet packet) {}
    default void acknowledged(Packet packet, long receivedAtNanos, boolean previouslyLost) {}
    default void lost(Packet packet) {}
    /** Retransmission timer expired; controllers may restart slow start. */
    default void timedOut(Packet packet) { lost(packet); }
    default void discarded(Packet packet) {}
    default void pathReset() {}
}
