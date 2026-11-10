package org.streamcollab.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.app.ControlFraming;
import org.streamcollab.server.app.Json;
import org.streamcollab.server.app.ServerConfig;
import org.streamcollab.server.app.StreamCollabServer;
import org.streamcollab.server.app.TlsContexts;
import org.streamcollab.server.auth.Account;
import org.streamcollab.server.auth.AccountStore;
import org.streamcollab.server.auth.PasswordHasher;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.ChatDeliver;
import org.streamcollab.server.routing.Messages.ChatReceipt;
import org.streamcollab.server.routing.Messages.ChatSend;
import org.streamcollab.server.routing.Messages.ChatStatus;
import org.streamcollab.server.routing.Messages.PresenceUpdate;
import org.streamcollab.server.routing.Messages.Target;
import org.streamcollab.server.routing.Messages.TargetKind;
import org.streamcollab.server.sessions.BindingProof;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ServerClock;

/**
 * Acceptance (Member 2): twenty clients log in over real TLS, bind, see each other, exchange
 * global and direct messages, and half of them disconnect (logout / silent timeout) without
 * restarting the server. UDP is replaced by {@link ServerFakeTransport}.
 */
class ServerTwentyClientsTest {
    private static final int N = 20;
    private static final PasswordHasher HASHER = new PasswordHasher(new SecureRandom());

    private Path dir;
    private ServerTestPki pki;
    private StreamCollabServer server;
    private ServerFakeTransport transport;
    private SSLContext clientTls;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<String> heartbeating = ConcurrentHashMap.newKeySet();
    private volatile boolean beating = true;

    /** A logged-in simulated agent: TLS control connection + fake UDP peer. */
    final class Agent implements AutoCloseable {
        final String user;
        final SSLSocket socket;
        final InputStream in;
        final OutputStream out;
        String sessionId;
        ServerFakeTransport.Peer udp;
        int req;

        Agent(String user) throws Exception {
            this.user = user;
            this.socket = (SSLSocket) clientTls.getSocketFactory().createSocket("localhost", server.controlPort());
            SSLParameters params = socket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(params);
            socket.setSoTimeout(10_000);
            in = new BufferedInputStream(socket.getInputStream());
            out = new BufferedOutputStream(socket.getOutputStream());
        }

        Map<String, Object> call(String type, Map<String, Object> body) throws Exception {
            ControlFraming.writeMessage(out, type, "r" + (++req), body, 65536);
            return Json.parseObject(ControlFraming.readFrame(in, 65536));
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> login(String password) throws Exception {
            Map<String, Object> hello = call("HELLO", Json.obj("protocol_version", 1L));
            assertEquals("HELLO_ACK", hello.get("type"));
            Map<String, Object> reply = call("LOGIN", Json.obj("username", user, "password", password));
            if ("LOGIN_OK".equals(reply.get("type"))) {
                sessionId = (String) ((Map<String, Object>) reply.get("body")).get("session_id");
            }
            return reply;
        }

        @SuppressWarnings("unchecked")
        void bind(Map<String, Object> loginOk, int port) {
            Map<String, Object> body = (Map<String, Object>) loginOk.get("body");
            byte[] bindKey = Base64.getUrlDecoder().decode((String) body.get("bind_key"));
            udp = transport.peer(sessionId, port);
            String nonce = "n" + Long.toHexString(new SecureRandom().nextLong()) + "xxxxxxxx";
            assertTrue(udp.bind(nonce, BindingProof.compute(bindKey, sessionId, nonce)).ok());
            heartbeating.add(user);
        }

        void send(String stream, Messages.Inbound m) {
            udp.send(stream, m);
        }

        @Override
        public void close() throws java.io.IOException {
            socket.close();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        dir = Files.createTempDirectory("sc-it");
        pki = ServerTestPki.create(dir);
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            accounts.add(new Account(user(i), "User " + i, HASHER.hash(("pw-" + user(i)).toCharArray(),
                    PasswordHasher.MIN_ITERATIONS), false));
        }
        Properties p = new Properties();
        p.setProperty("server_bind_address", "127.0.0.1");
        p.setProperty("server_tcp_port", "0");
        p.setProperty("heartbeat_interval_ms", "300");
        p.setProperty("session_timeout_ms", "1500");
        p.setProperty("presence_coalesce_ms", "20");
        p.setProperty("maintenance_interval_ms", "50");
        p.setProperty("auth_max_concurrent", "8");
        ServerConfig config = ServerConfig.from(p);
        SSLContext ssl = TlsContexts.serverContext(pki.keystore, ServerTestPki.KEYSTORE_PASSWORD.toCharArray(),
                "PKCS12");
        transport = new ServerFakeTransport();
        server = new StreamCollabServer(config, new AccountStore(accounts), HASHER, ssl, transport,
                ServerClock.SYSTEM);
        server.start();
        clientTls = clientContext(pki.truststore);
        pool.execute(this::heartbeatLoop);
    }

    @AfterEach
    void tearDown() {
        beating = false;
        server.close();
        pool.shutdownNow();
    }

    private Map<String, Agent> agents = new ConcurrentHashMap<>();

    private void heartbeatLoop() {
        while (beating) {
            for (String u : heartbeating) {
                Agent a = agents.get(u);
                if (a != null && a.udp != null) {
                    a.udp.send("control", new Messages.Heartbeat(System.currentTimeMillis()));
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static String user(int i) {
        return String.format("user%02d", i + 1);
    }

    @Test
    void twentyClientsLoginChatAndDisconnectWithoutServerRestart() throws Exception {
        // ---- 1. concurrent TLS login + UDP bind
        List<CompletableFuture<Void>> logins = new ArrayList<>();
        var wireIds = java.util.concurrent.ConcurrentHashMap.<Integer>newKeySet();
        for (int i = 0; i < N; i++) {
            final int idx = i;
            logins.add(CompletableFuture.runAsync(() -> {
                try {
                    Agent a = new Agent(user(idx));
                    Map<String, Object> ok = a.login("pw-" + user(idx));
                    assertEquals("LOGIN_OK", ok.get("type"), String.valueOf(ok));

                    var body = (Map<?, ?>) ok.get("body");
                    Object rawWireId = body.get("wire_session_id");

                    assertInstanceOf(Number.class, rawWireId);
                    long wireId = ((Number) rawWireId).longValue();
                    assertTrue(wireId > 0 && wireId <= Integer.MAX_VALUE,
                            "Wire session ID must fit the UDP header");

                    // Concurrent logins must receive distinct wire IDs.
                    assertTrue(wireIds.add((int) wireId), "Duplicate wire session ID");

                    // TLS and the server-side session must identify the same UDP context.
                    var session = server.sessions().get(a.sessionId).orElseThrow();
                    assertEquals(session.wireSessionId(), (int) wireId);
                    assertTrue(transport.keysInstalled.containsKey(a.sessionId), "keys before LOGIN_OK");
                    agents.put(a.user, a);
                    a.bind(ok, 20_000 + idx);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, pool));
        }
        CompletableFuture.allOf(logins.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        assertEquals(N, wireIds.size());
        assertEquals(N, server.sessions().activeSessions().size());

        // ---- 2. every client converges on a presence snapshot listing all 20 users
        for (Agent a : agents.values()) {
            assertNotNull(a.udp.await(PresenceUpdate.class, p -> p.users().size() == N, 5000),
                    a.user + " did not see 20 users");
        }

        // ---- 3. concurrent global chat: everyone receives the 19 messages of the others
        for (Agent a : agents.values()) {
            pool.execute(() -> a.send("global", new ChatSend("g-" + a.user, Target.global(), "hi from " + a.user)));
        }
        for (Agent a : agents.values()) {
            assertNotNull(a.udp.await(ChatReceipt.class, r -> r.messageId().equals("g-" + a.user)
                    && r.status() == ChatStatus.ACCEPTED_BY_SERVER, 5000));
            waitFor(() -> a.udp.count(ChatDeliver.class, d -> d.target().kind() == TargetKind.GLOBAL) == N - 1,
                    5000, a.user + " global count");
            assertEquals(0, a.udp.count(ChatDeliver.class, d -> d.senderId().equals(a.user)));
        }

        // ---- 4. direct chat i -> i+1 with recipient receipts; nobody else sees it
        for (int i = 0; i < N; i++) {
            Agent from = agents.get(user(i));
            String to = user((i + 1) % N);
            pool.execute(() -> from.send("dm-" + to, new ChatSend("d-" + from.user, Target.direct(to),
                    "secret for " + to)));
        }
        for (Agent a : agents.values()) {
            ChatDeliver dm = a.udp.await(ChatDeliver.class, d -> d.target().kind() == TargetKind.DIRECT, 5000);
            assertNotNull(dm, a.user + " got no DM");
            assertEquals("secret for " + a.user, dm.text());
            assertEquals(1, a.udp.count(ChatDeliver.class, d -> d.target().kind() == TargetKind.DIRECT));
            a.send("dm-" + dm.senderId(), new ChatReceipt(dm.messageId(), null, ChatStatus.DELIVERED_TO_RECIPIENT,
                    null));
        }
        for (int i = 0; i < N; i++) {
            Agent a = agents.get(user(i));
            String to = user((i + 1) % N);
            assertNotNull(a.udp.await(ChatReceipt.class, r -> r.messageId().equals("d-" + a.user)
                    && r.status() == ChatStatus.DELIVERED_TO_RECIPIENT && to.equals(r.recipientId()), 5000),
                    a.user + " missing delivery receipt");
        }

        // ---- 5. spoofing: user01 uses user02's session ID from its own endpoint -> rejected
        Agent u1 = agents.get(user(0));
        Agent u2 = agents.get(user(1));
        assertThrows(Exception.class, () -> u1.udp.sendAs(u2.sessionId, "global",
                new ChatSend("spoof", Target.global(), "I am user02")).toCompletableFuture().get(2, TimeUnit.SECONDS));

        // ---- 6. half disconnect: 5 log out over TLS, 5 go silent (heartbeat timeout)
        for (int i = 10; i < 15; i++) {
            Agent a = agents.get(user(i));
            heartbeating.remove(a.user);
            assertEquals("LOGOUT_OK", a.call("LOGOUT", Json.obj("session_id", a.sessionId)).get("type"));
        }
        for (int i = 15; i < N; i++) {
            Agent a = agents.get(user(i));
            heartbeating.remove(a.user);
            a.close(); // abrupt: TLS closed, no more UDP
        }
        waitFor(() -> server.sessions().activeSessions().size() == 10, 5000, "10 sessions left");
        for (int i = 0; i < 10; i++) {
            Agent a = agents.get(user(i));
            assertNotNull(a.udp.await(PresenceUpdate.class, p -> p.users().size() == 10, 5000));
        }
        for (int i = 10; i < 15; i++) {
            assertEquals(EndReason.LOGOUT, transport.closed.get(agents.get(user(i)).sessionId));
        }
        for (int i = 15; i < N; i++) {
            assertEquals(EndReason.HEARTBEAT_TIMEOUT, transport.closed.get(agents.get(user(i)).sessionId));
        }

        // ---- 7. server keeps working: DM to an offline user fails cleanly, re-login works
        Agent a0 = agents.get(user(0));
        a0.send("dm-" + user(12), new ChatSend("to-offline", Target.direct(user(12)), "are you there?"));
        ChatReceipt offline = a0.udp.await(ChatReceipt.class, r -> r.messageId().equals("to-offline"), 3000);
        assertNotNull(offline);
        assertEquals(ChatStatus.FAILED, offline.status());

        try (Agent back = new Agent(user(12))) {
            Map<String, Object> ok = back.login("pw-" + user(12));
            assertEquals("LOGIN_OK", ok.get("type"));
            agents.put(back.user, back);
            back.bind(ok, 30_012);
            waitFor(() -> server.sessions().activeSessions().size() == 11, 3000, "re-login active");
        }

        // ---- 8. wrong password is rejected and does not affect others
        try (Agent bad = new Agent(user(3))) {
            Map<String, Object> reply = bad.login("wrong");
            assertEquals("ERROR", reply.get("type"));
            assertTrue(Json.write(reply).contains("AUTH_FAILED"));
        }
        assertTrue(server.sessions().activeSessionForUser(user(3)).isPresent());
    }

    @Test
    void untrustedClientCertificateCheckFailsClosed() throws Exception {
        // A client that trusts a different CA must refuse the server (no trust-all fallback).
        Path otherDir = Files.createTempDirectory("sc-other");
        ServerTestPki other = ServerTestPki.create(otherDir);
        SSLContext wrongTrust = clientContext(other.truststore);
        try (SSLSocket s = (SSLSocket) wrongTrust.getSocketFactory().createSocket("localhost", server.controlPort())) {
            assertThrows(SSLHandshakeException.class, s::startHandshake);
        }
    }

    @Test
    void protocolViolationsOnControlChannelAreContained() throws Exception {
        try (Agent a = new Agent(user(0))) {
            Map<String, Object> early = a.call("LOGIN", Json.obj("username", user(0), "password", "x"));
            assertTrue(Json.write(early).contains("PROTOCOL_ERROR"), "LOGIN before HELLO");
        }
        try (Agent a = new Agent(user(0))) {
            // oversized length prefix: server answers PROTOCOL_ERROR and closes, without allocating it
            a.out.write(new byte[] {0x7f, 0, 0, 0});
            a.out.flush();
            String reply = ControlFraming.readFrame(a.in, 65536);
            assertTrue(reply.contains("PROTOCOL_ERROR"));
        }
        // and the server still serves new clients
        try (Agent ok = new Agent(user(1))) {
            assertEquals("LOGIN_OK", ok.login("pw-" + user(1)).get("type"));
        }
    }

    static SSLContext clientContext(Path truststore) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(truststore)) {
            ts.load(in, ServerTestPki.TRUSTSTORE_PASSWORD.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static void waitFor(java.util.function.BooleanSupplier cond, long timeoutMs, String what)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.sleep(10);
        }
    }
}
