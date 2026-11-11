package org.streamcollab.shared.congestion;

import org.streamcollab.shared.transport.TransportFeedback;
import org.streamcollab.shared.transport.TransportConfig;
import java.util.concurrent.TimeUnit;

/** Peer-loop confined AIMD controller. Transport owns in-flight accounting. */
public final class AimdController implements TransportFeedback {
    private static final int MTU = 1200;
    private final long initialRtt;
    private double window, threshold, tokens, rtt;
    private long updated, highest, recovery;
    private boolean initialized;

    /** Uses the transport's initial RTT until authenticated ACK samples arrive. */
    public AimdController() {
        this(TimeUnit.MILLISECONDS.toNanos(TransportConfig.defaultConfig().initialRttMs()));
    }

    public AimdController(long initialRttNanos) {
        if (initialRttNanos <= 0) throw new IllegalArgumentException("RTT must be positive");
        initialRtt = initialRttNanos;
        pathReset();
    }

    private void refill(long now) {
        if (initialized) tokens = Math.min(2 * MTU, tokens + Math.max(0, now - updated) * window / rtt);
        initialized = true;
        updated = now;
    }

    @Override public int allowedBytes(long now, long inFlight) {
        if (inFlight < 0) throw new IllegalArgumentException("Negative in-flight bytes");
        refill(now);
        return (int)Math.max(0, Math.min(tokens, window - inFlight));
    }

    @Override public void sent(Packet packet) {
        refill(packet.sentAtNanos());
        tokens = Math.max(0, tokens - packet.wireBytes());
        highest = Math.max(highest, packet.number());
    }

    @Override public void acknowledged(Packet packet, long receivedAt, boolean previouslyLost) {
        if (previouslyLost) return;
        refill(receivedAt);
        long sample = receivedAt - packet.sentAtNanos();
        if (sample > 0) rtt = 0.875 * rtt + 0.125 * sample;
        if (packet.number() <= recovery) return;
        window += window < threshold ? packet.wireBytes() : MTU * (double)packet.wireBytes() / window;
        window = Math.min(window, Integer.MAX_VALUE);
    }

    @Override public void lost(Packet packet) {
        if (packet.number() <= recovery) return;
        recovery = highest;
        threshold = window = Math.max(2 * MTU, window / 2);
        tokens = Math.min(tokens, MTU);
    }

    @Override public void pathReset() {
        window = 10 * MTU; threshold = Double.POSITIVE_INFINITY;
        tokens = 2 * MTU; rtt = initialRtt;
        updated = 0; highest = recovery = -1; initialized = false;
    }

    public long congestionWindowBytes() { return (long)window; }
}
