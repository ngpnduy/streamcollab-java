        if (rangeCount < 0 || rangeCount > MAX_ACK_RANGES) {
            throw new IllegalArgumentException("Invalid ACK range count.");
        }

        if (rangeCount > remaining / RANGE_SIZE) {
            throw new IllegalArgumentException("ACK range data is truncated");
        }

        if (remaining % RANGE_SIZE != 0
            || rangeCount != remaining / RANGE_SIZE) {
            throw new IllegalArgumentException("ACK frame length mismatch.");
        }
