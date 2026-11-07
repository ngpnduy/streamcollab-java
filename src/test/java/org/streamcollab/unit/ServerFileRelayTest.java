package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.routing.FileRelay;
import org.streamcollab.server.routing.Messages.FileAccept;
import org.streamcollab.server.routing.Messages.FileCancel;
import org.streamcollab.server.routing.Messages.FileChunk;
import org.streamcollab.server.routing.Messages.FileComplete;
import org.streamcollab.server.routing.Messages.FileFinish;
import org.streamcollab.server.routing.Messages.FileOffer;
import org.streamcollab.server.routing.Messages.FileOfferNotice;
import org.streamcollab.server.routing.Messages.FileReject;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.RelayTransfer;
import org.streamcollab.server.routing.RouteResult;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionManager;
import org.streamcollab.unit.ServerTestSupport.ManualClock;
import org.streamcollab.unit.ServerTestSupport.RecordingPort;

class ServerFileRelayTest {
    private static final String SHA = "a".repeat(64);
    private static final int CHUNK = 4;

    private final ManualClock clock = new ManualClock();
    private final SessionManager sm = ServerTestSupport.sessionManager(clock);
    private final RecordingPort port = new RecordingPort();
    private final OutboundSender out = new OutboundSender(port, 16, 16);
    /** Relay window 12 bytes = 3 chunks of 4 bytes. */
    private final FileRelay relay = new FileRelay(sm, out, clock, new FileRelay.Limits(
            1000, 8, 255, 2, 10, 12, 64, 200, 60_000, 30_000, 60_000, 100));
    private final Session alice;
    private final Session bob;
    private final Session carol;

    ServerFileRelayTest() {
        sm.addListener(relay);
        sm.addListener(out);
        alice = ServerTestSupport.online(sm, "alice", 1);
        bob = ServerTestSupport.online(sm, "bob", 2);
        carol = ServerTestSupport.online(sm, "carol", 3);
    }

    private FileOffer offer(String id, long size) {
        return new FileOffer(id, "bob", "report.pdf", size, CHUNK, SHA);
    }

    private static FileChunk chunk(String id, long index, int len) {
        return new FileChunk(id, index, index * CHUNK, new byte[len]);
    }

    @Test
    void happyPathRelaysAndCompletesOnlyAfterVerifiedHash() {
        assertTrue(relay.onOffer(alice, offer("t1", 10)).accepted());
        FileOfferNotice notice = port.to("bob", FileOfferNotice.class).get(0);
        assertEquals("alice", notice.senderId());
        assertEquals(StreamKey.file("t1"), port.sentTo("bob").get(0).stream());

        relay.onAccept(bob, new FileAccept("t1"));
        assertEquals(1, port.to("alice", FileAccept.class).size());
        assertTrue(relay.onChunk(alice, chunk("t1", 0, 4)).accepted());
        assertTrue(relay.onChunk(alice, chunk("t1", 1, 4)).accepted());
        assertTrue(relay.onChunk(alice, chunk("t1", 2, 2)).accepted());
        assertEquals(3, port.to("bob", FileChunk.class).size());
        relay.onFinish(alice, new FileFinish("t1"));
        assertEquals(1, port.to("bob", FileFinish.class).size());
        assertTrue(port.to("alice", FileComplete.class).isEmpty(), "FINISH is not completion");

        relay.onComplete(bob, new FileComplete("t1", SHA));
        assertEquals(1, port.to("alice", FileComplete.class).size());
        assertEquals(RelayTransfer.State.COMPLETED, relay.get("t1").orElseThrow().state());
        assertEquals(10, relay.get("t1").orElseThrow().relayedBytes());

        // A completed transfer is never retroactively cancelled.
        relay.onCancel(alice, new FileCancel("t1", "oops"));
        assertEquals(RelayTransfer.State.COMPLETED, relay.get("t1").orElseThrow().state());
        assertTrue(port.to("bob", FileCancel.class).isEmpty());
    }

    @Test
    void uppercaseShaFromSharedCodecIsAcceptedAndComparedCaseInsensitively() {
        relay.onOffer(alice, new FileOffer("u1", "bob", "a.bin", 4, CHUNK, "AB".repeat(32)));
        assertEquals("ab".repeat(32), port.to("bob", FileOfferNotice.class).get(0).sha256());
        relay.onAccept(bob, new FileAccept("u1"));
        relay.onChunk(alice, chunk("u1", 0, 4));
        relay.onFinish(alice, new FileFinish("u1"));
        relay.onComplete(bob, new FileComplete("u1", "Ab".repeat(32)));
        assertEquals(RelayTransfer.State.COMPLETED, relay.get("u1").orElseThrow().state());
    }

    @Test
    void relayWindowIsBoundedInBytesWhateverTheChunkSize() {
        FileRelay.Limits l = new FileRelay.Limits(100L << 20, 65381, 255, 4, 64, 512 * 1024, 8, 1, 1, 1, 0, 0);
        assertEquals(8, l.windowChunks(65381), "512 KiB / 64 KiB chunks = 8");
        assertEquals(4, l.windowChunks(131_072), "bytes bound wins for big chunks");
        assertEquals(8, l.windowChunks(1200), "message cap (transport budget) wins for small chunks");
        assertEquals(1, new FileRelay.Limits(10, 10, 1, 1, 1, 100, 8, 1, 1, 1, 0, 0).windowChunks(1000),
                "at least one chunk");
    }

    @Test
    void zeroByteFileCompletesWithoutChunks() {
        String emptySha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        relay.onOffer(alice, new FileOffer("t0", "bob", "empty.txt", 0, CHUNK, emptySha));
        relay.onAccept(bob, new FileAccept("t0"));
        assertFalse(relay.onChunk(alice, chunk("t0", 0, 1)).accepted(), "no chunks for empty file");
        // That protocol violation failed t0; start over to check the clean path.
        relay.onOffer(alice, new FileOffer("t0b", "bob", "empty.txt", 0, CHUNK, emptySha));
        relay.onAccept(bob, new FileAccept("t0b"));
        relay.onFinish(alice, new FileFinish("t0b"));
        relay.onComplete(bob, new FileComplete("t0b", emptySha));
        assertEquals(RelayTransfer.State.COMPLETED, relay.get("t0b").orElseThrow().state());
    }

    @Test
    void onlyAuthorizedPartiesCanDriveTheTransfer() {
        relay.onOffer(alice, offer("t2", 8));
        // Carol tries to accept Bob's offer and to inject a chunk.
        assertFalse(relay.onAccept(carol, new FileAccept("t2")).accepted());
        assertTrue(port.to("alice", FileAccept.class).isEmpty());
        relay.onAccept(bob, new FileAccept("t2"));
        assertFalse(relay.onChunk(carol, chunk("t2", 0, 4)).accepted());
        assertFalse(relay.onChunk(bob, chunk("t2", 0, 4)).accepted(), "recipient cannot send data");
        assertTrue(port.to("carol", FileChunk.class).isEmpty());
        assertTrue(port.to("bob", FileChunk.class).isEmpty());
        assertEquals(RelayTransfer.State.ACCEPTED, relay.get("t2").orElseThrow().state());
    }

    @Test
    void malformedChunksFailTheTransferForBothSides() {
        relay.onOffer(alice, offer("t3", 10));
        relay.onAccept(bob, new FileAccept("t3"));
        RouteResult bad = relay.onChunk(alice, new FileChunk("t3", 1, 5, new byte[4])); // wrong offset
        assertFalse(bad.accepted());
        assertEquals(RelayTransfer.State.FAILED, relay.get("t3").orElseThrow().state());
        assertEquals(1, port.to("alice", FileCancel.class).size());
        assertEquals(1, port.to("bob", FileCancel.class).size());

        relay.onOffer(alice, offer("t4", 10));
        relay.onAccept(bob, new FileAccept("t4"));
        assertFalse(relay.onChunk(alice, chunk("t4", 0, 3)).accepted(), "short non-final chunk");
        relay.onOffer(alice, offer("t5", 10));
        relay.onAccept(bob, new FileAccept("t5"));
        assertFalse(relay.onChunk(alice, chunk("t5", 3, 4)).accepted(), "index beyond size");
    }

    @Test
    void offerValidationAndLimits() {
        relay.onOffer(alice, new FileOffer("x1", "dave", "a.txt", 1, CHUNK, SHA));
        assertEquals(ErrorCode.PEER_OFFLINE.name(), port.to("alice", FileReject.class).get(0).reason());
        relay.onOffer(alice, new FileOffer("x2", "bob", "a.txt", 5000, CHUNK, SHA)); // > max 1000
        relay.onOffer(alice, new FileOffer("x3", "bob", "a\u0000.txt", 1, CHUNK, SHA));
        relay.onOffer(alice, new FileOffer("x4", "bob", "a.txt", 1, CHUNK, "nothex"));
        relay.onOffer(alice, new FileOffer("x5", "alice", "a.txt", 1, CHUNK, SHA));
        assertEquals(5, port.to("alice", FileReject.class).size());
        assertTrue(port.to("bob", FileOfferNotice.class).isEmpty());

        relay.onOffer(alice, offer("y1", 1));
        relay.onOffer(alice, offer("y2", 1));
        relay.onOffer(alice, offer("y3", 1)); // per-user limit 2
        assertEquals(ErrorCode.BACKPRESSURE.name(), port.to("alice", FileReject.class).get(5).reason());
        // transfer IDs are never reused
        relay.onReject(bob, new FileReject("y1", "no thanks"));
        relay.onOffer(alice, offer("y1", 1));
        assertEquals(ErrorCode.INVALID_REQUEST.name(), port.to("alice", FileReject.class).get(7).reason());
    }

    @Test
    void rejectAndHashMismatchNeverComplete() {
        relay.onOffer(alice, offer("r1", 4));
        relay.onReject(bob, new FileReject("r1", "no"));
        assertEquals("no", port.to("alice", FileReject.class).get(0).reason());
        assertEquals(RelayTransfer.State.REJECTED, relay.get("r1").orElseThrow().state());

        relay.onOffer(alice, offer("h1", 4));
        relay.onAccept(bob, new FileAccept("h1"));
        relay.onChunk(alice, chunk("h1", 0, 4));
        relay.onFinish(alice, new FileFinish("h1"));
        relay.onComplete(bob, new FileComplete("h1", "b".repeat(64)));
        assertEquals(RelayTransfer.State.FAILED, relay.get("h1").orElseThrow().state());
        assertTrue(port.to("alice", FileComplete.class).isEmpty());
        assertEquals(ErrorCode.HASH_MISMATCH.name(), port.to("alice", FileCancel.class).get(0).reason());
    }

    @Test
    void slowRecipientBlocksSenderWithinBoundedWindowThenFails() throws Exception {
        port.manualAck = true; // bob's transport never ACKs relayed chunks
        relay.onOffer(alice, offer("w1", 1000));
        relay.onAccept(bob, new FileAccept("w1"));
        for (int i = 0; i < 3; i++) {
            assertTrue(relay.onChunk(alice, chunk("w1", i, 4)).accepted());
        }
        RelayTransfer t = relay.get("w1").orElseThrow();
        assertEquals(3, t.inFlightChunks(), "window = 3 chunks held at most");

        // 4th chunk waits for window space (200 ms admission timeout) and then fails the transfer.
        long start = System.nanoTime();
        RouteResult r = relay.onChunk(alice, chunk("w1", 3, 4));
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertFalse(r.accepted());
        assertEquals(ErrorCode.BACKPRESSURE, r.error());
        assertTrue(waitedMs >= 150, "sender lane was held back (backpressure), waited " + waitedMs + " ms");
        assertEquals(3, port.to("bob", FileChunk.class).size(), "no chunk beyond the window was relayed");
        assertEquals(RelayTransfer.State.FAILED, t.state());
        assertEquals(ErrorCode.BACKPRESSURE.name(), port.to("alice", FileCancel.class).get(0).reason());
    }

    @Test
    void windowSpaceReleasedByAckLetsTransferContinue() throws Exception {
        port.manualAck = true;
        relay.onOffer(alice, offer("w2", 1000));
        relay.onAccept(bob, new FileAccept("w2"));
        for (int i = 0; i < 3; i++) {
            relay.onChunk(alice, chunk("w2", i, 4));
        }
        CompletableFuture<RouteResult> blocked = CompletableFuture.supplyAsync(
                () -> relay.onChunk(alice, chunk("w2", 3, 4)));
        Thread.sleep(50);
        assertFalse(blocked.isDone());
        port.ackAll(); // recipient drains
        assertTrue(blocked.get(2, TimeUnit.SECONDS).accepted());
        assertEquals(4, port.to("bob", FileChunk.class).size());
    }

    @Test
    void cancelWakesBlockedSenderAndNotifiesOtherParty() throws Exception {
        port.manualAck = true;
        relay.onOffer(alice, offer("c1", 1000));
        relay.onAccept(bob, new FileAccept("c1"));
        for (int i = 0; i < 3; i++) {
            relay.onChunk(alice, chunk("c1", i, 4));
        }
        CompletableFuture<RouteResult> blocked = CompletableFuture.supplyAsync(
                () -> relay.onChunk(alice, chunk("c1", 3, 4)));
        Thread.sleep(30);
        relay.onCancel(bob, new FileCancel("c1", "changed my mind"));
        RouteResult r = blocked.get(1, TimeUnit.SECONDS);
        assertTrue(r.accepted(), "ignored after cancel, not an error");
        assertEquals(3, port.to("bob", FileChunk.class).size());
        assertEquals("changed my mind", port.to("alice", FileCancel.class).get(0).reason());
        // Duplicate cancel is idempotent.
        relay.onCancel(bob, new FileCancel("c1", "again"));
        assertEquals(1, port.to("alice", FileCancel.class).size());
    }

    @Test
    void participantDisconnectFailsTransferAndTimeoutsApply() {
        relay.onOffer(alice, offer("d1", 8));
        relay.onAccept(bob, new FileAccept("d1"));
        sm.expire(bob.sessionId(), EndReason.HEARTBEAT_TIMEOUT);
        assertEquals(RelayTransfer.State.FAILED, relay.get("d1").orElseThrow().state());
        assertEquals(ErrorCode.PEER_OFFLINE.name(), port.to("alice", FileCancel.class).get(0).reason());

        Session bob2 = ServerTestSupport.online(sm, "bob", 22);
        relay.onOffer(alice, offer("o1", 8));
        clock.advanceMs(60_001);
        relay.sweep();
        assertEquals(RelayTransfer.State.FAILED, relay.get("o1").orElseThrow().state());
        assertEquals(ErrorCode.TIMEOUT.name(), port.to("bob", FileCancel.class).get(0).reason());
        assertEquals(bob2.sessionId(), port.sentTo("bob").get(port.sentTo("bob").size() - 1).target().sessionId());
        clock.advanceMs(60_001);
        relay.sweep();
        assertTrue(relay.get("o1").isEmpty(), "tombstone evicted");
    }
}
