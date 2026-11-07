package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.sessions.BindResult;
import org.streamcollab.server.sessions.BindingProof;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.server.sessions.SessionManager;
import org.streamcollab.server.sessions.SessionState;
import org.streamcollab.unit.ServerTestSupport.ManualClock;

class ServerSessionManagerTest {
    private final ManualClock clock = new ManualClock();
    private final SessionManager sm = new SessionManager(clock, new SecureRandom(),
            new SessionManager.Limits(3, 10_000, 5_000));
    private final List<String> events = new ArrayList<>();

    ServerSessionManagerTest() {
        sm.addListener(new SessionListener() {
            @Override
            public void onSessionActivated(Session s) {
                events.add("active:" + s.userId());
            }

            @Override
            public void onSessionEnded(Session s, EndReason r) {
                events.add("ended:" + s.userId() + ":" + r);
            }
        });
    }

    private static final String NONCE = "abcdefghijklmnop";

    @Test
    void sessionIsNotOnlineUntilUdpBindingIsProven() {
        Session s = sm.create("alice", "Alice", ServerTestSupport.endpoint(5000));
        assertEquals(SessionState.AWAITING_BIND, s.state());
        assertTrue(sm.activeSessionForUser("alice").isEmpty());
        assertTrue(sm.activeSessions().isEmpty());

        BindResult r = sm.bindUdpEndpoint(s.sessionId(), ServerTestSupport.endpoint(6000), NONCE,
                BindingProof.compute(s.bindKeyCopy(), s.sessionId(), NONCE));
        assertTrue(r.ok());
        assertTrue(r.firstBind());
        assertEquals(SessionState.ACTIVE, s.state());
        assertEquals(ServerTestSupport.endpoint(6000), s.udpEndpoint());
        assertEquals(List.of("active:alice"), events);
    }

    @Test
    void wrongProofOrOtherSessionsKeyIsRejected() {
        Session a = sm.create("alice", "Alice", null);
        Session b = sm.create("bob", "Bob", null);
        // Bob tries to bind Alice's session with his own key.
        String forged = BindingProof.compute(b.bindKeyCopy(), a.sessionId(), NONCE);
        BindResult r = sm.bindUdpEndpoint(a.sessionId(), ServerTestSupport.endpoint(7000), NONCE, forged);
        assertFalse(r.ok());
        assertEquals(ErrorCode.AUTH_FAILED, r.error());
        assertEquals(SessionState.AWAITING_BIND, a.state());

        BindResult garbage = sm.bindUdpEndpoint(a.sessionId(), ServerTestSupport.endpoint(7000), NONCE, "%%%");
        assertFalse(garbage.ok());
        BindResult unknown = sm.bindUdpEndpoint("s_nope", ServerTestSupport.endpoint(7000), NONCE, forged);
        assertEquals(ErrorCode.SESSION_EXPIRED, unknown.error());
    }

    @Test
    void replayedBindNonceIsRejected() {
        Session a = sm.create("alice", "Alice", null);
        String proof = BindingProof.compute(a.bindKeyCopy(), a.sessionId(), NONCE);
        assertTrue(sm.bindUdpEndpoint(a.sessionId(), ServerTestSupport.endpoint(6000), NONCE, proof).ok());
        // An attacker replays the captured bind from another endpoint.
        BindResult replay = sm.bindUdpEndpoint(a.sessionId(), ServerTestSupport.endpoint(6666), NONCE, proof);
        assertFalse(replay.ok());
        assertEquals(ServerTestSupport.endpoint(6000), a.udpEndpoint());
        // A fresh proof (legitimate NAT rebinding) moves the endpoint without a new activation.
        String n2 = "qrstuvwxyz012345";
        BindResult rebind = sm.bindUdpEndpoint(a.sessionId(), ServerTestSupport.endpoint(6001), n2,
                BindingProof.compute(a.bindKeyCopy(), a.sessionId(), n2));
        assertTrue(rebind.ok());
        assertFalse(rebind.firstBind());
        assertEquals(ServerTestSupport.endpoint(6001), a.udpEndpoint());
        assertEquals(1, events.stream().filter(e -> e.startsWith("active")).count());
    }

    @Test
    void newLoginReplacesOldSessionOfSameUser() {
        Session first = ServerTestSupport.online(sm, "alice", 6000);
        Session second = sm.create("alice", "Alice", null);
        assertNotEquals(first.sessionId(), second.sessionId());
        assertEquals(SessionState.ENDED, first.state());
        assertTrue(sm.get(first.sessionId()).isEmpty());
        assertTrue(events.contains("ended:alice:REPLACED"));
    }

    @Test
    void sessionLimitIsEnforced() {
        sm.create("a", "A", null);
        sm.create("b", "B", null);
        sm.create("c", "C", null);
        ServerException e = assertThrows(ServerException.class, () -> sm.create("d", "D", null));
        assertEquals(ErrorCode.BACKPRESSURE, e.code());
        // Re-login of an existing user is still allowed at the limit (it replaces).
        sm.create("a", "A", null);
        assertEquals(3, sm.liveSessionCount());
    }

    @Test
    void sweepExpiresUnboundAndSilentSessions() {
        Session unbound = sm.create("carol", "Carol", null);
        Session alive = ServerTestSupport.online(sm, "alice", 6000);
        Session silent = ServerTestSupport.online(sm, "bob", 6001);
        clock.advanceMs(6_000); // > bind timeout 5000
        sm.touch(alive);
        assertEquals(1, sm.sweep());
        assertEquals(SessionState.ENDED, unbound.state());
        clock.advanceMs(6_000); // bob silent for 12 s > 10 s, alice for 6 s
        assertEquals(1, sm.sweep());
        assertEquals(SessionState.ENDED, silent.state());
        assertEquals(SessionState.ACTIVE, alive.state());
        assertTrue(events.contains("ended:carol:BIND_TIMEOUT"));
        assertTrue(events.contains("ended:bob:HEARTBEAT_TIMEOUT"));
    }

    @Test
    void expireIsIdempotentAndEndedSessionCannotBind() {
        Session s = sm.create("alice", "Alice", null);
        assertTrue(sm.expire(s.sessionId(), EndReason.LOGOUT));
        assertFalse(sm.expire(s.sessionId(), EndReason.LOGOUT));
        assertEquals(1, events.stream().filter(e -> e.startsWith("ended")).count());
        BindResult r = sm.bindUdpEndpoint(s.sessionId(), ServerTestSupport.endpoint(1), NONCE, "x");
        assertEquals(ErrorCode.SESSION_EXPIRED, r.error());
    }

    @Test
    void listenerMayCallBackIntoManagerWithoutDeadlock() {
        sm.addListener(new SessionListener() {
            @Override
            public void onSessionEnded(Session s, EndReason r) {
                sm.activeSessions();
                sm.expire(s.sessionId(), r); // re-entrant, already ended -> false
            }
        });
        Session s = ServerTestSupport.online(sm, "alice", 6000);
        assertTrue(sm.expire(s.sessionId(), EndReason.LOGOUT));
    }
}
