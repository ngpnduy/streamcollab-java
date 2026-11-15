package org.streamcollab.unit;

import org.junit.jupiter.api.Test;
import org.streamcollab.shared.congestion.CubicController;
import org.streamcollab.shared.transport.TransportFeedback.Packet;
import static org.junit.jupiter.api.Assertions.*;

class CubicControllerTest {
    @Test void pacingLossEpochAndLateAck() {
        var controller = new CubicController(100_000_000);
        assertEquals(2400, controller.allowedBytes(0, 0));
        var first = new Packet(0, 1200, 0);
        var second = new Packet(1, 1200, 0);
        controller.sent(first);
        controller.sent(second);
        assertEquals(0, controller.allowedBytes(0, 2400));
        controller.lost(first);
        assertEquals(8400, controller.congestionWindowBytes());
        controller.lost(second);
        assertEquals(8400, controller.congestionWindowBytes());
        controller.acknowledged(first, 100_000_000, true);
        assertEquals(8400, controller.congestionWindowBytes());
        controller.pathReset();
        assertEquals(12000, controller.congestionWindowBytes());
    }

    @Test void timeoutRestartsSlowStartAndApplicationIdleDoesNotInflateWindow() {
        var controller = new CubicController(100_000_000);
        var lost = new Packet(0, 1200, 0);
        controller.sent(lost);
        controller.timedOut(lost);
        assertEquals(1200, controller.congestionWindowBytes());
        assertEquals(1200, controller.allowedBytes(1_000_000_000, 0));
        var retry = new Packet(1, 1200, 1_000_000_000);
        controller.sent(retry);
        controller.acknowledged(retry, 1_050_000_000, false);
        assertEquals(2400, controller.congestionWindowBytes());
        controller.pathReset();
        var small = new Packet(2, 100, 2_000_000_000);
        controller.sent(small);
        controller.acknowledged(small, 2_050_000_000, false);
        assertEquals(12000, controller.congestionWindowBytes());
        controller.allowedBytes(100_000_000_000L, 0);
        assertEquals(12000, controller.congestionWindowBytes());
    }

    @Test void cubicAvoidanceGrowsAndNewLossReducesAgain() {
        var controller = new CubicController(100_000_000);
        controller.sent(new Packet(0, 1200, 0));
        controller.lost(new Packet(0, 1200, 0));
        long number = 1;
        for (int round = 0; round < 100; round++) {
            long now = (round + 1) * 100_000_000L;
            var packets = new java.util.ArrayList<Packet>();
            // Keep a full flight so this exercises congestion avoidance, including its convex region.
            int count = (int)Math.ceil(controller.congestionWindowBytes() / 1200.0);
            for (int i = 0; i < count; i++) {
                var packet = new Packet(number++, 1200, now);
                controller.sent(packet);
                packets.add(packet);
            }
            for (var packet : packets) controller.acknowledged(packet, now + 50_000_000, false);
        }
        assertTrue(controller.congestionWindowBytes() > 12000);
        long before = controller.congestionWindowBytes();
        var packet = new Packet(number, 1200, 11_000_000_000L);
        controller.sent(packet);
        controller.lost(packet);
        assertEquals((long)(before * 0.7), controller.congestionWindowBytes(), 1);
    }
}
