package org.streamcollab.unit.transport;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.*;
import org.streamcollab.shared.transport.internal.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.streamcollab.unit.transport.UdpAckOnlyCheck.*;

class RemoteCloseAckRaceTest {
    @Test @org.junit.jupiter.api.Timeout(15)
    void remoteCloseWaitsForTheTerminalMessageAck() throws Exception {
        try (var a = endpoint(); var b = endpoint();
             var aw = new UdpSendWorker(a, 8); var bw = new UdpSendWorker(b, 8);
             var alice = new UdpTransport(); var bob = new UdpTransport()) {
            var holdAcks = new AtomicBoolean();
            var sawClose = new CountDownLatch(1);
            var ar = alice.bindPeer("bob", 7, true, UdpAckOnlyCheck::testSeal, wire -> {
                var header = PacketHeader.fromBytes(wire);
                if (holdAcks.get() && header.packetType() == PacketType.ACK.getValue())
                    throw new GeneralSecurityException("Hold terminal ACK");
                if (holdAcks.get() && header.packetType() == PacketType.DATA.getValue())
                    sawClose.countDown();
                return testOpen(wire);
            }, aw.createPort(b.localAddress()), (now, flight) -> 1200).toCompletableFuture().get();
            var br = bob.bindPeer("alice", 7, false, UdpAckOnlyCheck::testSeal, UdpAckOnlyCheck::testOpen,
                    bw.createPort(a.localAddress()), (now, flight) -> 1200).toCompletableFuture().get();
            startReader(a, b, ar);
            startReader(b, a, br);
            int stream = alice.openStream("bob", ReliableTransport.StreamPurpose.FILE).toCompletableFuture().get(2, TimeUnit.SECONDS);
            holdAcks.set(true);
            var sending = alice.send("bob", stream, "terminal", new byte[]{42}, Instant.now().plusSeconds(8)).toCompletableFuture();
            assertInstanceOf(TransportEvent.MessageReceived.class, bob.receive().toCompletableFuture().get(2, TimeUnit.SECONDS));
            var closing = bob.closeStream("alice", stream).toCompletableFuture();
            assertTrue(sawClose.await(2, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertFalse(sending.isDone(), "CLOSE must not cancel a terminal message awaiting its ACK");
            holdAcks.set(false);
            assertEquals(ReliableTransport.DeliveryStatus.PEER_RECEIVED, sending.get(5, TimeUnit.SECONDS).status());
            closing.get(5, TimeUnit.SECONDS);
        }
    }
}
