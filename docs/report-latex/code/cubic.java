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
