package org.streamcollab.shared.congestion;

import java.util.concurrent.TimeUnit;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.transport.TransportConfig;
import org.streamcollab.shared.transport.TransportFeedback;

/**
 * Peer-loop confined CUBIC (RFC 9438 sections 4.2-4.8) with Reno slow start
 * and a two-datagram token bucket. All window values are wire bytes.
 */
public final class CubicController implements TransportFeedback {
    private static final int MTU = ProtocolLimits.MAX_UDP_PAYLOAD_BYTES;
    private static final double BETA = 0.7;
    private static final double C = 0.4;
    private final long initialRtt;
    private double window, threshold, maximum, prior, estimate, k, rtt, tokens;
    private long updated, highest, recovery, flight, limitedUntil;
    private double epochSeconds;
    private boolean initialized, epochStarted, timeoutRecovery;

    public CubicController() {
        this(TimeUnit.MILLISECONDS.toNanos(TransportConfig.defaultConfig().initialRttMs()));
    }

    public CubicController(long initialRttNanos) {
        if (initialRttNanos <= 0) throw new IllegalArgumentException("RTT must be positive");
        initialRtt = initialRttNanos;
        pathReset();
    }

    private void advance(long now) {
        if (initialized) {
            long elapsed = Math.max(0, now - updated);
            tokens = Math.min(2.0 * MTU, tokens + elapsed * window / rtt);
            // Exclude application-limited time from the cubic epoch.
            if (epochStarted && flight > 0)
                epochSeconds += Math.max(0, Math.min(now, limitedUntil) - updated) / 1e9;
        }
        initialized = true;
        updated = now;
    }

    @Override public int allowedBytes(long now, long inFlight) {
        if (inFlight < 0) throw new IllegalArgumentException("Negative in-flight bytes");
        advance(now);
        return (int)Math.max(0, Math.min(tokens, window - inFlight));
    }

    @Override public void sent(Packet packet) {
        advance(packet.sentAtNanos());
        flight += packet.wireBytes();
        highest = Math.max(highest, packet.number());
        tokens = Math.max(0, tokens - packet.wireBytes());
        if (flight + MTU >= window) limitedUntil = packet.sentAtNanos() + (long)rtt;
    }

    @Override public void acknowledged(Packet packet, long now, boolean previouslyLost) {
        if (previouslyLost) return;
        advance(now);
        flight -= packet.wireBytes();
        long sample = now - packet.sentAtNanos();
        if (sample > 0) rtt = 0.875 * rtt + 0.125 * sample;
        if (packet.number() <= recovery || now > limitedUntil) return;
        if (window < threshold) {
            window = Math.min(threshold, window + packet.wireBytes());
        } else {
            if (!epochStarted) {
                epochStarted = true;
                epochSeconds = 0;
                if (timeoutRecovery || maximum < window) maximum = window;
                k = Math.cbrt(Math.max(0, (maximum - window) / (C * MTU)));
                estimate = window;
                timeoutRecovery = false;
            }
            double alpha = estimate >= prior ? 1 : 3 * (1 - BETA) / (1 + BETA);
            estimate += alpha * MTU * packet.wireBytes() / window;
            double cubic = cubicWindow(epochSeconds);
            double target = Math.clamp(cubicWindow(epochSeconds + rtt / 1e9), window, 1.5 * window);
            window = cubic < estimate ? Math.max(window, estimate)
                    : window + (target - window) * packet.wireBytes() / window;
        }
        window = Math.min(window, Integer.MAX_VALUE);
    }

    private double cubicWindow(double seconds) {
        double delta = seconds - k;
        return C * MTU * delta * delta * delta + maximum;
    }

    @Override public void lost(Packet packet) {
        flight -= packet.wireBytes();
        if (packet.number() <= recovery) return;
        recovery = highest;
        prior = window;
        maximum = window < maximum ? window * (1 + BETA) / 2 : window;
        threshold = Math.max(2.0 * MTU, window * BETA);
        window = threshold;
        epochStarted = false;
        tokens = Math.min(tokens, MTU);
    }

    @Override public void timedOut(Packet packet) {
        boolean newRecovery = packet.number() > recovery;
        lost(packet);
        if (newRecovery) {
            window = MTU;
            timeoutRecovery = true;
        }
    }

    @Override public void discarded(Packet packet) { flight -= packet.wireBytes(); }

    @Override public void pathReset() {
        window = 10.0 * MTU;
        threshold = Double.POSITIVE_INFINITY;
        maximum = prior = estimate = window;
        tokens = 2.0 * MTU;
        rtt = initialRtt;
        updated = flight = limitedUntil = 0;
        highest = recovery = -1;
        k = epochSeconds = 0;
        initialized = epochStarted = timeoutRecovery = false;
    }

    public long congestionWindowBytes() { return (long)window; }
}
