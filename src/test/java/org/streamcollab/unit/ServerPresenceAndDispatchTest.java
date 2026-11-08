package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.app.InboundDispatcher;
import org.streamcollab.server.presence.PresenceService;
import org.streamcollab.server.routing.ChatRouter;
import org.streamcollab.server.routing.FileRelay;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.ChatDeliver;
import org.streamcollab.server.routing.Messages.ChatSend;
import org.streamcollab.server.routing.Messages.HeartbeatAck;
import org.streamcollab.server.routing.Messages.PresenceUpdate;
import org.streamcollab.server.routing.Messages.Target;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.Router;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionManager;
import org.streamcollab.server.sessions.SessionState;
import org.streamcollab.unit.ServerTestSupport.ManualClock;
import org.streamcollab.unit.ServerTestSupport.RecordingPort;

class ServerPresenceAndDispatchTest {
    private final ManualClock clock = new ManualClock();
    private final SessionManager sm = ServerTestSupport.sessionManager(clock);
    private final RecordingPort port = new RecordingPort();
    private final OutboundSender out = new OutboundSender(port, 64, 64);
    private final ChatRouter chat = new ChatRouter(sm, out, clock, new ChatRouter.Limits(4000, 15_000, 64, 64));
    private final FileRelay files = new FileRelay(sm, out, clock, new FileRelay.Limits(
            1000, 1200, 255, 4, 64, 80, 64, 1000, 60_000, 60_000, 60_000, 100));
    private final PresenceService presence = new PresenceService(sm, out, clock, 0, 60_000);
    private final ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    private final InboundDispatcher dispatcher = new InboundDispatcher(sm, new Router(chat, files), presence, out,
            exec, 4, 3);

    ServerPresenceAndDispatchTest() {
        sm.addListener(dispatcher);
        sm.addListener(chat);
        sm.addListener(files);
        sm.addListener(presence);
        sm.addListener(out);
    }

    @AfterEach
    void shutdown() {
        exec.shutdownNow();
    }

    @Test
    void presenceSnapshotsHaveIncreasingRevisionsAndOnlyActiveUsers() {
        Session a = ServerTestSupport.online(sm, "alice", 1);
        sm.create("pending", "Pending", null); // not bound -> not online
        PresenceUpdate p1 = presence.publishNow();
        assertEquals(List.of("alice"), p1.users().stream().map(Messages.UserEntry::userId).toList());
        ServerTestSupport.online(sm, "bob", 2);
        PresenceUpdate p2 = presence.publishNow();
        assertTrue(p2.revision() > p1.revision());
        assertEquals(2, p2.users().size());
        assertEquals(p2.revision(), presence.publishNow().revision(), "no change -> same revision");
        sm.expire(a.sessionId(), EndReason.LOGOUT);
        PresenceUpdate p3 = presence.publishNow();
        assertTrue(p3.revision() > p2.revision());
        assertEquals(List.of("bob"), p3.users().stream().map(Messages.UserEntry::userId).toList());
        assertFalse(port.to("bob", PresenceUpdate.class).isEmpty());
    }

    @Test
    void publisherCoalescesBursts() throws Exception {
        PresenceService coalescing = new PresenceService(sm, out, clock, 100, 60_000);
        sm.addListener(coalescing);
        coalescing.start();
        try {
            for (int i = 0; i < 10; i++) {
                ServerTestSupport.online(sm, "u" + i, 100 + i);
            }
            long deadline = System.currentTimeMillis() + 3000;
            while (coalescing.snapshot().users().size() < 10 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(10, coalescing.snapshot().users().size());
            assertTrue(coalescing.snapshot().revision() < 10, "burst of 10 activations coalesced, revision="
                    + coalescing.snapshot().revision());
        } finally {
            coalescing.stop();
        }
    }

    @Test
    void heartbeatTouchesSessionAndIsEchoed() throws Exception {
        Session a = ServerTestSupport.online(sm, "alice", 1);
        clock.advanceMs(9_000);
        dispatcher.onMessage(a.sessionId(), a.udpEndpoint(), "ctl", new Messages.Heartbeat(42))
                .toCompletableFuture().get(1, TimeUnit.SECONDS);
        clock.advanceMs(9_000); // 18 s since bind, 9 s since heartbeat
        sm.sweep();
        assertEquals(SessionState.ACTIVE, a.state());
        assertEquals(42, port.to("alice", HeartbeatAck.class).get(0).timestamp());
    }

    @Test
    void messagesFromWrongEndpointOrUnboundSessionAreRejected() {
        Session a = ServerTestSupport.online(sm, "alice", 1);
        ServerTestSupport.online(sm, "bob", 2);
        Session unbound = sm.create("carol", "Carol", null);
        ChatSend m = new ChatSend("m1", Target.global(), "x");
        assertCode(ErrorCode.PROTOCOL_ERROR,
                dispatcher.onMessage(a.sessionId(), ServerTestSupport.endpoint(9999), "chat", m));
        assertCode(ErrorCode.PROTOCOL_ERROR, dispatcher.onMessage(unbound.sessionId(), null, "chat", m));
        assertCode(ErrorCode.SESSION_EXPIRED, dispatcher.onMessage("s_unknown", a.udpEndpoint(), "chat", m));
        assertTrue(port.to("bob", ChatDeliver.class).isEmpty());
    }

    @Test
    void messagesOfOneStreamAreProcessedInOrder() throws Exception {
        Session a = ServerTestSupport.online(sm, "alice", 1);
        ServerTestSupport.online(sm, "bob", 2);
        List<CompletionStage<Void>> stages = new ArrayList<>();
        for (int i = 0; i < 4; i++) { // lane capacity 4
            stages.add(dispatcher.onMessage(a.sessionId(), a.udpEndpoint(), "global",
                    new ChatSend("o" + i, Target.global(), "n" + i)));
        }
        for (CompletionStage<Void> s : stages) {
            s.toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
        List<String> order = port.to("bob", ChatDeliver.class).stream().map(ChatDeliver::text).toList();
        assertEquals(List.of("n0", "n1", "n2", "n3"), order);
    }

    @Test
    void laneAndStreamCountsAreBounded() {
        Session a = ServerTestSupport.online(sm, "alice", 1);
        // Block the lane: a FILE_CHUNK waiting for relay window space keeps the lane busy.
        port.manualAck = true;
        ServerTestSupport.online(sm, "bob", 2);
        files.onOffer(a, new Messages.FileOffer("tx", "bob", "f", 1000, 10, "a".repeat(64)));
        files.onAccept(sm.activeSessionForUser("bob").orElseThrow(), new Messages.FileAccept("tx"));
        List<CompletionStage<Void>> results = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 20; i++) {
            results.add(dispatcher.onMessage(a.sessionId(), a.udpEndpoint(), "file-tx",
                    new Messages.FileChunk("tx", i, i * 10L, new byte[10])));
        }
        long rejected = results.stream().filter(s -> s.toCompletableFuture().isCompletedExceptionally()).count();
        assertTrue(rejected >= 20 - 4 - 1 - 8, "beyond lane capacity -> BACKPRESSURE, rejected=" + rejected);
        assertTrue(dispatcher.laneCount(a.sessionId()) <= 3);
        dispatcher.onMessage(a.sessionId(), a.udpEndpoint(), "s2", new Messages.Heartbeat(1));
        dispatcher.onMessage(a.sessionId(), a.udpEndpoint(), "s3", new Messages.Heartbeat(1));
        assertTrue(dispatcher.laneCount(a.sessionId()) <= 3, "max lanes per session respected");
        sm.expire(a.sessionId(), EndReason.LOGOUT);
        assertEquals(0, dispatcher.laneCount(a.sessionId()));
    }

    @Test
    void logoutOverUdpEndsSession() throws Exception {
        Session a = ServerTestSupport.online(sm, "alice", 1);
        dispatcher.onMessage(a.sessionId(), a.udpEndpoint(), "ctl", new Messages.Logout());
        long deadline = System.currentTimeMillis() + 1000;
        while (a.state() != SessionState.ENDED && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(SessionState.ENDED, a.state());
    }

    private static void assertCode(ErrorCode code, CompletionStage<Void> stage) {
        try {
            stage.toCompletableFuture().join();
            throw new AssertionError("expected failure " + code);
        } catch (CompletionException e) {
            assertTrue(e.getCause() instanceof ServerException, "cause " + e.getCause());
            assertEquals(code, ((ServerException) e.getCause()).code());
        }
    }
}
