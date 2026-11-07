package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.routing.ChatRouter;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.ChatDeliver;
import org.streamcollab.server.routing.Messages.ChatReceipt;
import org.streamcollab.server.routing.Messages.ChatSend;
import org.streamcollab.server.routing.Messages.ChatStatus;
import org.streamcollab.server.routing.Messages.Target;
import org.streamcollab.server.routing.Messages.TargetKind;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.RouteResult;
import org.streamcollab.server.routing.StreamKey;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionManager;
import org.streamcollab.server.sessions.SessionState;
import org.streamcollab.unit.ServerTestSupport.ManualClock;
import org.streamcollab.unit.ServerTestSupport.RecordingPort;

class ServerChatRouterTest {
    private final ManualClock clock = new ManualClock();
    private final SessionManager sm = ServerTestSupport.sessionManager(clock);
    private final RecordingPort port = new RecordingPort();
    /** window 4 in flight + 8 queued per recipient. */
    private final OutboundSender out = new OutboundSender(port, 4, 8);
    private final ChatRouter chat = new ChatRouter(sm, out, clock, new ChatRouter.Limits(100, 15_000, 2, 16));
    private final List<String> ended = new ArrayList<>();
    private final Session alice;
    private final Session bob;
    private final Session carol;

    ServerChatRouterTest() {
        sm.addListener(chat);
        sm.addListener(out);
        sm.addListener(new org.streamcollab.server.sessions.SessionListener() {
            @Override
            public void onSessionEnded(Session s, EndReason r) {
                ended.add(s.userId() + ":" + r);
            }
        });
        out.setOverloadHandler(s -> sm.expire(s.sessionId(), EndReason.SLOW_CONSUMER));
        alice = ServerTestSupport.online(sm, "alice", 1);
        bob = ServerTestSupport.online(sm, "bob", 2);
        carol = ServerTestSupport.online(sm, "carol", 3);
    }

    private static ChatReceipt delivered(String deliveryId) {
        return new ChatReceipt(deliveryId, null, ChatStatus.DELIVERED_TO_RECIPIENT, null);
    }

    @Test
    void globalChatReachesEveryoneElseAndSenderGetsServerAcceptance() {
        RouteResult r = chat.onChatSend(alice, new ChatSend("m1", Target.global(), "hello all"));
        assertTrue(r.accepted());
        assertEquals(1, port.to("bob", ChatDeliver.class).size());
        assertEquals(1, port.to("carol", ChatDeliver.class).size());
        assertTrue(port.to("alice", ChatDeliver.class).isEmpty(), "sender does not get its own copy");
        ChatDeliver d = port.to("bob", ChatDeliver.class).get(0);
        assertEquals("alice", d.senderId());
        assertEquals("alice:m1", d.messageId(), "delivered under the server-namespaced ID");
        assertEquals(TargetKind.GLOBAL, d.target().kind());
        ChatReceipt receipt = port.to("alice", ChatReceipt.class).get(0);
        assertEquals(ChatStatus.ACCEPTED_BY_SERVER, receipt.status());
        assertEquals("m1", receipt.messageId(), "sender sees its own ID");
        assertEquals(StreamKey.globalChat(), port.sentTo("bob").get(0).stream());
    }

    @Test
    void directChatReachesOnlyRecipientAndDeliveryNeedsRecipientReceipt() {
        chat.onChatSend(alice, new ChatSend("m2", Target.direct("bob"), "psst"));
        assertEquals(1, port.to("bob", ChatDeliver.class).size());
        assertTrue(port.to("carol", ChatDeliver.class).isEmpty(), "C must not see A->B");
        assertEquals(StreamKey.direct("alice", "bob"), port.sentTo("bob").get(0).stream());
        assertEquals(ChatStatus.ACCEPTED_BY_SERVER, port.to("alice", ChatReceipt.class).get(0).status());

        RouteResult spoof = chat.onChatReceipt(carol, delivered("alice:m2"));
        assertFalse(spoof.accepted());
        assertEquals(1, port.to("alice", ChatReceipt.class).size());

        chat.onChatReceipt(bob, new ChatReceipt("alice:m2", "someone-else", ChatStatus.DELIVERED_TO_RECIPIENT, null));
        ChatReceipt done = port.to("alice", ChatReceipt.class).get(1);
        assertEquals(ChatStatus.DELIVERED_TO_RECIPIENT, done.status());
        assertEquals("m2", done.messageId());
        assertEquals("bob", done.recipientId(), "recipient id comes from the session, not the payload");
        assertEquals(0, chat.pendingCount());

        chat.onChatReceipt(bob, delivered("alice:m2"));
        assertEquals(2, port.to("alice", ChatReceipt.class).size(), "duplicate receipt not forwarded");
    }

    @Test
    void offlineRecipientFailsWithPeerOffline() {
        chat.onChatSend(alice, new ChatSend("m3", Target.direct("dave"), "anyone?"));
        ChatReceipt r = port.to("alice", ChatReceipt.class).get(0);
        assertEquals(ChatStatus.FAILED, r.status());
        assertEquals(ErrorCode.PEER_OFFLINE, r.error());
    }

    @Test
    void missingReceiptTimesOutAndLateReceiptIsIgnored() {
        chat.onChatSend(alice, new ChatSend("m4", Target.direct("bob"), "hi"));
        clock.advanceMs(15_000);
        assertEquals(1, chat.sweep(), "deadline reached exactly -> timeout (>= boundary)");
        ChatReceipt failed = port.to("alice", ChatReceipt.class).get(1);
        assertEquals(ErrorCode.TIMEOUT, failed.error());
        chat.onChatReceipt(bob, delivered("alice:m4"));
        assertEquals(2, port.to("alice", ChatReceipt.class).size(), "timeout wins over a late receipt");
    }

    /** Report item 02: a receipt after the deadline but before the sweep must not be accepted. */
    @Test
    void receiptAfterDeadlineButBeforeSweepIsTimeout() {
        chat.onChatSend(alice, new ChatSend("late", Target.direct("bob"), "hi"));
        clock.advanceMs(15_001); // no sweep() call
        RouteResult r = chat.onChatReceipt(bob, delivered("alice:late"));
        assertFalse(r.accepted());
        assertEquals(ErrorCode.TIMEOUT, r.error());
        List<ChatReceipt> receipts = port.to("alice", ChatReceipt.class);
        assertEquals(2, receipts.size(), "ACCEPTED + exactly one final status");
        assertEquals(ChatStatus.FAILED, receipts.get(1).status());
        assertEquals(ErrorCode.TIMEOUT, receipts.get(1).error());
        assertEquals(0, chat.sweep(), "nothing left for the sweep");

        chat.onChatSend(alice, new ChatSend("early", Target.direct("bob"), "hi"));
        clock.advanceMs(14_999);
        assertTrue(chat.onChatReceipt(bob, delivered("alice:early")).accepted(), "before deadline -> delivered");
        assertEquals(ChatStatus.DELIVERED_TO_RECIPIENT, port.to("alice", ChatReceipt.class).get(3).status());
    }

    /** Report item 02: receipt and sweep racing at the deadline produce exactly one final status. */
    @Test
    void receiptVersusSweepRaceHasSingleOutcome() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 300; i++) {
                String id = "race" + i;
                chat.onChatSend(alice, new ChatSend(id, Target.direct("bob"), "x"));
                clock.advanceMs(15_000);
                CountDownLatch go = new CountDownLatch(1);
                Future<?> a = pool.submit(() -> {
                    go.await();
                    return chat.onChatReceipt(bob, delivered("alice:" + id));
                });
                Future<?> b = pool.submit(() -> {
                    go.await();
                    return chat.sweep();
                });
                go.countDown();
                a.get(5, TimeUnit.SECONDS);
                b.get(5, TimeUnit.SECONDS);
                long finals = port.to("alice", ChatReceipt.class).stream()
                        .filter(r -> r.messageId().equals(id) && r.status() != ChatStatus.ACCEPTED_BY_SERVER).count();
                assertEquals(1, finals, "exactly one final status for " + id);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void recipientDisconnectFailsPendingMessages() {
        chat.onChatSend(alice, new ChatSend("m5", Target.direct("bob"), "hi"));
        sm.expire(bob.sessionId(), EndReason.HEARTBEAT_TIMEOUT);
        ChatReceipt failed = port.to("alice", ChatReceipt.class).get(1);
        assertEquals(ErrorCode.PEER_OFFLINE, failed.error());
    }

    @Test
    void duplicateSendIsNotRedeliveredButReceiptIsRepeated() {
        chat.onChatSend(alice, new ChatSend("m6", Target.global(), "once"));
        chat.onChatSend(alice, new ChatSend("m6", Target.global(), "once"));
        assertEquals(1, port.to("bob", ChatDeliver.class).size());
        assertEquals(2, port.to("alice", ChatReceipt.class).size());
    }

    /** Report item 01: concurrent duplicate CHAT_SEND must be routed exactly once. */
    @Test
    void concurrentDuplicateSendsAreRoutedExactlyOnce() throws Exception {
        SessionManager big = ServerTestSupport.sessionManager(clock);
        RecordingPort p = new RecordingPort();
        OutboundSender o = new OutboundSender(p, 100_000, 0);
        ChatRouter router = new ChatRouter(big, o, clock, new ChatRouter.Limits(100, 15_000, 2, 4096));
        big.addListener(router);
        Session a = ServerTestSupport.online(big, "alice", 11);
        ServerTestSupport.online(big, "bob", 12);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            int pairs = 1000;
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < pairs; i++) {
                ChatSend m = new ChatSend("dup" + i, Target.global(), "t" + i);
                CountDownLatch go = new CountDownLatch(1);
                futures.add(pool.submit(() -> {
                    go.await();
                    return router.onChatSend(a, m);
                }));
                futures.add(pool.submit(() -> {
                    go.await();
                    return router.onChatSend(a, m);
                }));
                go.countDown();
            }
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            Map<String, Integer> perId = new HashMap<>();
            for (ChatDeliver d : p.to("bob", ChatDeliver.class)) {
                perId.merge(d.messageId(), 1, Integer::sum);
            }
            assertEquals(pairs, perId.size());
            assertTrue(perId.values().stream().allMatch(n -> n == 1), "one CHAT_DELIVER per message_id");
            long accepted = p.to("alice", ChatReceipt.class).stream()
                    .filter(r -> r.status() == ChatStatus.ACCEPTED_BY_SERVER).count();
            assertTrue(accepted >= pairs && accepted <= 2L * pairs, "receipts: " + accepted);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Report item 03: two senders may use the same local ID; receipts go to the right sender. */
    @Test
    void sameLocalIdFromTwoSendersDoesNotCollide() {
        chat.onChatSend(alice, new ChatSend("local-id-1", Target.direct("carol"), "from alice"));
        chat.onChatSend(bob, new ChatSend("local-id-1", Target.direct("carol"), "from bob"));
        List<ChatDeliver> atCarol = port.to("carol", ChatDeliver.class);
        assertEquals(2, atCarol.size());
        assertEquals(List.of("alice:local-id-1", "bob:local-id-1"), atCarol.stream().map(ChatDeliver::messageId).toList());
        assertEquals(ChatStatus.ACCEPTED_BY_SERVER, port.to("bob", ChatReceipt.class).get(0).status());

        chat.onChatReceipt(carol, delivered("bob:local-id-1"));
        assertEquals(ChatStatus.DELIVERED_TO_RECIPIENT, port.to("bob", ChatReceipt.class).get(1).status());
        assertEquals(1, port.to("alice", ChatReceipt.class).size(), "alice's message is still pending");
        chat.onChatReceipt(carol, delivered("alice:local-id-1"));
        assertEquals(ChatStatus.DELIVERED_TO_RECIPIENT, port.to("alice", ChatReceipt.class).get(1).status());
    }

    @Test
    void invalidTextSelfTargetAndPendingLimit() {
        chat.onChatSend(alice, new ChatSend("m7", Target.global(), "x".repeat(101)));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(0).error());
        chat.onChatSend(alice, new ChatSend("m8", Target.direct("alice"), "me"));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(1).error());
        chat.onChatSend(alice, new ChatSend("bad id!", Target.global(), "x"));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(2).error());
        chat.onChatSend(alice, new ChatSend("bob:spoof", Target.global(), "x"));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(3).error(),
                "':' is reserved for server-namespaced IDs");

        port.clear();
        chat.onChatSend(alice, new ChatSend("p1", Target.direct("bob"), "1"));
        chat.onChatSend(alice, new ChatSend("p2", Target.direct("bob"), "2"));
        chat.onChatSend(alice, new ChatSend("p3", Target.direct("bob"), "3")); // limit 2 pending
        ChatReceipt third = port.to("alice", ChatReceipt.class).get(2);
        assertEquals(ErrorCode.BACKPRESSURE, third.error());
        assertEquals(2, port.to("bob", ChatDeliver.class).size());
        // BACKPRESSURE is retryable: the same ID is evaluated again once a slot frees up.
        chat.onChatReceipt(bob, delivered("alice:p1"));
        chat.onChatSend(alice, new ChatSend("p3", Target.direct("bob"), "3"));
        assertEquals(3, port.to("bob", ChatDeliver.class).size());
    }

    /**
     * Report item 04: a slow recipient is never silently skipped. Messages are queued (bounded); when
     * the queue overflows the recipient is disconnected as a slow consumer. Memory stays bounded.
     */
    @Test
    void slowRecipientIsQueuedThenDisconnectedNeverSilentlySkipped() {
        port.slowUsers.add("carol"); // carol's transport never ACKs
        for (int i = 0; i < 12; i++) { // 4 in flight + 8 queued
            chat.onChatSend(alice, new ChatSend("g" + i, Target.global(), "msg " + i));
        }
        assertEquals(4, out.inFlight(carol));
        assertEquals(8, out.queued(carol));
        assertEquals(4, port.to("carol", ChatDeliver.class).size(), "only the window is handed to transport");
        assertEquals(12, port.to("bob", ChatDeliver.class).size(), "healthy recipient unaffected");
        assertEquals(SessionState.ACTIVE, carol.state());

        chat.onChatSend(alice, new ChatSend("g12", Target.global(), "one too many"));
        assertEquals(SessionState.ENDED, carol.state(), "overflow -> slow consumer disconnected");
        assertTrue(ended.contains("carol:SLOW_CONSUMER"));
        assertEquals(0, out.queued(carol), "queue released");
        assertEquals(13, port.to("bob", ChatDeliver.class).size());

        port.ackAll();
        chat.onChatSend(alice, new ChatSend("g13", Target.global(), "after"));
        assertEquals(14, port.to("bob", ChatDeliver.class).size());
        assertEquals(14, port.to("alice", ChatReceipt.class).size());
    }

    @Test
    void queuedMessagesAreDeliveredInOrderWhenRecipientCatchesUp() {
        port.slowUsers.add("carol");
        for (int i = 0; i < 10; i++) {
            chat.onChatSend(alice, new ChatSend("q" + i, Target.global(), "n" + i));
        }
        port.ackAll();
        List<String> texts = port.to("carol", ChatDeliver.class).stream().map(ChatDeliver::text).toList();
        assertEquals(List.of("n0", "n1", "n2", "n3", "n4", "n5", "n6", "n7", "n8", "n9"), texts);
        assertEquals(0, out.inFlight(carol));
    }

    /** Report item 05: receipts are bounded too; a sender that never drains them is disconnected. */
    @Test
    void receiptsToASlowSenderAreBounded() {
        port.slowUsers.add("alice");
        int sent = 0;
        while (alice.isActive() && sent < 100) {
            chat.onChatSend(alice, new ChatSend("r" + sent, Target.global(), "x"));
            sent++;
        }
        assertEquals(SessionState.ENDED, alice.state());
        assertEquals(13, sent, "4 in flight + 8 queued receipts, the 13th overflows");
        assertTrue(port.to("alice", ChatReceipt.class).size() <= 4, "never more than the window outstanding");
        assertTrue(ended.contains("alice:SLOW_CONSUMER"));
    }

    @Test
    void slowConsumerDisconnectFailsPendingDirectMessage() {
        port.slowUsers.add("bob");
        for (int i = 0; i < 2; i++) { // fills pending limit but not the queue
            chat.onChatSend(alice, new ChatSend("x" + i, Target.direct("bob"), "x"));
        }
        // flood bob via global until he overflows
        for (int i = 0; i < 20 && bob.isActive(); i++) {
            chat.onChatSend(carol, new ChatSend("c" + i, Target.global(), "x"));
        }
        assertEquals(SessionState.ENDED, bob.state());
        long offline = port.to("alice", ChatReceipt.class).stream()
                .filter(r -> r.error() == ErrorCode.PEER_OFFLINE).count();
        assertEquals(2, offline, "pending direct messages fail once each");
        assertTrue(Messages.validId("msg-0f8e2b1a-7c66-4b7e-9e0a-2d7f9b1e3c44"), "client UUID IDs are valid");
    }
}
