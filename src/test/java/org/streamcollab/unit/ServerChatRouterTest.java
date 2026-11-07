package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.routing.ChatRouter;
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
import org.streamcollab.unit.ServerTestSupport.ManualClock;
import org.streamcollab.unit.ServerTestSupport.RecordingPort;

class ServerChatRouterTest {
    private final ManualClock clock = new ManualClock();
    private final SessionManager sm = ServerTestSupport.sessionManager(clock);
    private final RecordingPort port = new RecordingPort();
    private final OutboundSender out = new OutboundSender(port, 4);
    private final ChatRouter chat = new ChatRouter(sm, out, clock, new ChatRouter.Limits(100, 15_000, 2, 16));
    private final Session alice;
    private final Session bob;
    private final Session carol;

    ServerChatRouterTest() {
        sm.addListener(chat);
        sm.addListener(out);
        alice = ServerTestSupport.online(sm, "alice", 1);
        bob = ServerTestSupport.online(sm, "bob", 2);
        carol = ServerTestSupport.online(sm, "carol", 3);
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
        assertEquals(TargetKind.GLOBAL, d.target().kind());
        List<ChatReceipt> receipts = port.to("alice", ChatReceipt.class);
        assertEquals(ChatStatus.ACCEPTED_BY_SERVER, receipts.get(0).status());
        assertEquals(StreamKey.globalChat(), port.sentTo("bob").get(0).stream());
    }

    @Test
    void directChatReachesOnlyRecipientAndDeliveryNeedsRecipientReceipt() {
        chat.onChatSend(alice, new ChatSend("m2", Target.direct("bob"), "psst"));
        assertEquals(1, port.to("bob", ChatDeliver.class).size());
        assertTrue(port.to("carol", ChatDeliver.class).isEmpty(), "C must not see A->B");
        assertEquals(StreamKey.direct("alice", "bob"), port.sentTo("bob").get(0).stream());
        assertEquals(ChatStatus.ACCEPTED_BY_SERVER, port.to("alice", ChatReceipt.class).get(0).status());

        // Carol forges a delivery receipt for Bob's message: ignored.
        RouteResult spoof = chat.onChatReceipt(carol, new ChatReceipt("m2", null,
                ChatStatus.DELIVERED_TO_RECIPIENT, null));
        assertFalse(spoof.accepted());
        assertEquals(1, port.to("alice", ChatReceipt.class).size());

        chat.onChatReceipt(bob, new ChatReceipt("m2", "someone-else", ChatStatus.DELIVERED_TO_RECIPIENT, null));
        ChatReceipt delivered = port.to("alice", ChatReceipt.class).get(1);
        assertEquals(ChatStatus.DELIVERED_TO_RECIPIENT, delivered.status());
        assertEquals("bob", delivered.recipientId(), "recipient id comes from the session, not the payload");
        assertEquals(0, chat.pendingCount());

        // Duplicate receipt: no second forward.
        chat.onChatReceipt(bob, new ChatReceipt("m2", null, ChatStatus.DELIVERED_TO_RECIPIENT, null));
        assertEquals(2, port.to("alice", ChatReceipt.class).size());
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
        clock.advanceMs(15_001);
        assertEquals(1, chat.sweep());
        ChatReceipt failed = port.to("alice", ChatReceipt.class).get(1);
        assertEquals(ChatStatus.FAILED, failed.status());
        assertEquals(ErrorCode.TIMEOUT, failed.error());
        chat.onChatReceipt(bob, new ChatReceipt("m4", null, ChatStatus.DELIVERED_TO_RECIPIENT, null));
        assertEquals(2, port.to("alice", ChatReceipt.class).size(), "timeout wins over a late receipt");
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

    @Test
    void invalidTextSelfTargetAndPendingLimit() {
        chat.onChatSend(alice, new ChatSend("m7", Target.global(), "x".repeat(101)));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(0).error());
        chat.onChatSend(alice, new ChatSend("m8", Target.direct("alice"), "me"));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(1).error());
        chat.onChatSend(alice, new ChatSend("bad id!", Target.global(), "x"));
        assertEquals(ErrorCode.INVALID_REQUEST, port.to("alice", ChatReceipt.class).get(2).error());

        port.clear();
        chat.onChatSend(alice, new ChatSend("p1", Target.direct("bob"), "1"));
        chat.onChatSend(alice, new ChatSend("p2", Target.direct("bob"), "2"));
        chat.onChatSend(alice, new ChatSend("p3", Target.direct("bob"), "3")); // limit 2 pending
        ChatReceipt third = port.to("alice", ChatReceipt.class).get(2);
        assertEquals(ErrorCode.BACKPRESSURE, third.error());
        assertEquals(2, port.to("bob", ChatDeliver.class).size());
    }

    @Test
    void slowRecipientDoesNotGrowServerQueues() {
        port.manualAck = true; // nobody ACKs: carol's outbound window (4) fills
        for (int i = 0; i < 10; i++) {
            chat.onChatSend(alice, new ChatSend("g" + i, Target.global(), "flood " + i));
        }
        assertEquals(4, port.to("carol", ChatDeliver.class).size(), "bounded by outbound window");
        assertEquals(4, out.inFlight(carol));
        assertTrue(out.refusedCount() > 0);
        port.ackAll();
        assertEquals(0, out.inFlight(carol));
        chat.onChatSend(alice, new ChatSend("g-after", Target.global(), "recovered"));
        assertEquals(5, port.to("carol", ChatDeliver.class).size());
    }
}
