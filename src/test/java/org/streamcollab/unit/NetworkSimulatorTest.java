package org.streamcollab.unit;

import java.net.*;
import org.junit.jupiter.api.Test;
import org.streamcollab.fixtures.ImpairedDatagramIo;
import static org.junit.jupiter.api.Assertions.*;

class NetworkSimulatorTest {
    @Test void delayedQueueHasAHardBoundAndLossIsExplicit() throws Exception {
        var stats = new ImpairedDatagramIo.Stats();
        var profile = new ImpairedDatagramIo.Profile(0, 5000, 0, 0, 7);
        try (var socket = new DatagramSocket();
             var io = new ImpairedDatagramIo(socket, 1200, profile, stats)) {
            for (int i = 0; i < 300; i++)
                io.send(new byte[1200], new InetSocketAddress("127.0.0.1", 9));
            assertEquals(256, stats.peakQueued.get());
            assertEquals(44, stats.overflow.get());
        }
        var loss = new ImpairedDatagramIo.Stats();
        try (var socket = new DatagramSocket();
             var io = new ImpairedDatagramIo(socket, 1200, new ImpairedDatagramIo.Profile(1, 0, 0, 0, 7), loss)) {
            io.send(new byte[]{1}, new InetSocketAddress("127.0.0.1", 9));
            assertEquals(1, loss.dropped.get());
            assertEquals(0, loss.peakQueued.get());
        }
    }
}
