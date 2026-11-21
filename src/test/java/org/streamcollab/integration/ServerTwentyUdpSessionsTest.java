package org.streamcollab.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.streamcollab.shared.models.AppMessage.MessageType.CHAT_DELIVER;
import static org.streamcollab.shared.models.AppMessage.MessageType.CHAT_RECEIPT;
import static org.streamcollab.shared.models.AppMessage.MessageType.CHAT_SEND;
import static org.streamcollab.shared.models.AppMessage.MessageType.HEARTBEAT;
import static org.streamcollab.shared.models.AppMessage.MessageType.PRESENCE_UPDATE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.streamcollab.client.app.ClientSessionProvider;
import org.streamcollab.client.app.ServerSessionProvider;
import org.streamcollab.client.connection.LoginCredentials;
import org.streamcollab.client.connection.ServerEndpoint;
import org.streamcollab.client.connection.TlsControlChannelFactory;
import org.streamcollab.client.connection.VerifiedControlChannel;
import org.streamcollab.server.app.ReliableUdpAdapter;
import org.streamcollab.server.app.ServerConfig;
import org.streamcollab.server.app.StreamCollabServer;
import org.streamcollab.server.app.TlsContexts;
import org.streamcollab.server.auth.Account;
import org.streamcollab.server.auth.AccountStore;
import org.streamcollab.server.auth.PasswordHasher;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionListener;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.ChatDeliverBody;
import org.streamcollab.shared.models.MessageSchemas.ChatReceiptBody;
import org.streamcollab.shared.models.MessageSchemas.ChatSendBody;
import org.streamcollab.shared.models.MessageSchemas.HeartbeatBody;
import org.streamcollab.shared.models.MessageSchemas.PresenceUpdateBody;
import org.streamcollab.shared.models.MessageSchemas.ReceiptStatus;
import org.streamcollab.shared.models.MessageSchemas.Target;
import org.streamcollab.shared.models.MessageSchemas.TargetKind;
import org.streamcollab.shared.protocol.MessageCodec;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.TransportEvent;

/**
 * Member 2 system check: twenty real sessions through the real server stack — TLS login, HMAC UDP binding,
 * AES-GCM authenticated datagrams, Member 1's reliable UDP transport with per-session AIMD, and the server's
 * {@link ReliableUdpAdapter} — on loopback in one JVM. It follows the Member 5 twenty-session plan
 * (docs/system-runbook.md) and adds the slow-receiver check:
 *
 * <ol>
 *   <li>20 concurrent logins; every client sees all 20 users in presence.</li>
 *   <li>All 20 send a global message at the same time; user02..user11 send direct messages to
 *       user12..user20 (Member 5's fixed pairs). Each global message reaches every other online user exactly
 *       once; each direct message reaches only its recipient; senders get DELIVERED_TO_RECIPIENT.</li>
 *   <li>Concurrent disconnect while others keep chatting: user05/user15 log out, user10/user20 vanish
 *       silently. The server ends the sessions (LOGOUT / heartbeat or transport timeout), releases their UDP
 *       peers, and the 16 remaining sessions stay usable.</li>
 *   <li>The four accounts reconnect with fresh sessions, no server restart.</li>
 *   <li>Slow receiver: one client stops reading while staying alive; a flood of global messages must not grow
 *       the server's queue for it beyond {@code outbound_window_per_session + outbound_queue_per_session}, and
 *       the other clients keep receiving every message.</li>
 * </ol>
 * Counts are written to {@code target/twenty-udp-sessions.md} (override with
 * {@code -Dstreamcollab.sessionsReport=<path>}) as evidence for docs/test-results.
 */
@Timeout(240)
class ServerTwentyUdpSessionsTest {
    private static final int N = 20;
    private static final String PASSWORD = "twenty-session-pw";
    private static final int WINDOW = 16;
    private static final int QUEUE = 64;
    private static final int FLOOD = 300;

    private final Map<String, String> report = new LinkedHashMap<>();
    private final ConcurrentLinkedQueue<String> endEvents = new ConcurrentLinkedQueue<>();

    /** One real client session (no UI): TLS control channel + verified UDP binding. */
    static final class UdpClient implements AutoCloseable {
        final String user;
        final ClientSessionProvider provider;
        final TlsControlChannelFactory connector;
        final ServerEndpoint endpoint;
        VerifiedControlChannel channel;
        ClientSessionProvider.Identity identity;
        ClientSessionProvider.Binding binding;
        String sessionId;
        int controlStream;
        int chatStream;
        final Map<String, Integer> directStreams = new ConcurrentHashMap<>();
        final List<AppMessage> received = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger heartbeatsSent = new AtomicInteger();
        volatile boolean reading = true;
        volatile boolean running = true;
        final CountDownLatch resume = new CountDownLatch(1);
        Thread reader;
        Thread heart;

        UdpClient(String user, ClientSessionProvider provider, TlsControlChannelFactory connector,
                  ServerEndpoint endpoint) {
            this.user = user;
            this.provider = provider;
            this.connector = connector;
            this.endpoint = endpoint;
        }

        void login() throws Exception {
            channel = connector.connect(endpoint);
            try (var credentials = new LoginCredentials(user, PASSWORD.toCharArray())) {
                identity = provider.authenticate(endpoint, channel, credentials);
            }
            sessionId = identity.sessionId();
            binding = provider.bind(endpoint, channel, identity);
            controlStream = open(StreamPurpose.CONTROL);
            chatStream = open(StreamPurpose.CHAT);
            reader = Thread.ofVirtual().name("it-reader-" + user).start(this::readLoop);
            long interval = identity.heartbeatInterval(Duration.ofSeconds(2)).toMillis();
            heart = Thread.ofVirtual().name("it-heartbeat-" + user).start(() -> {
                while (running) {
                    try {
                        send(controlStream, new AppMessage(HEARTBEAT, null,
                                new HeartbeatBody(System.currentTimeMillis())));
                        heartbeatsSent.incrementAndGet();
                        Thread.sleep(interval);
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        // transport closed or busy; the next beat retries
                    }
                }
            });
        }

        int open(StreamPurpose purpose) throws Exception {
            return binding.transport().openStream(binding.peerId(), purpose).toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
        }

        java.util.concurrent.CompletableFuture<?> send(int stream, AppMessage message) {
            return binding.transport().send(binding.peerId(), stream, UUID.randomUUID().toString(),
                    MessageCodec.encodeMessage(message), Instant.now().plusSeconds(15)).toCompletableFuture();
        }

        void sendGlobal(String id, String text) throws Exception {
            send(chatStream, new AppMessage(CHAT_SEND, null,
                    new ChatSendBody(id, new Target(TargetKind.GLOBAL, null), text))).get(15, TimeUnit.SECONDS);
        }

        void sendDirect(String id, String to, String text) throws Exception {
            // Never block inside computeIfAbsent: its bin lock would pin the virtual thread's carrier.
            Integer stream = directStreams.get(to);
            if (stream == null) {
                int opened = open(StreamPurpose.CHAT);
                Integer raced = directStreams.putIfAbsent(to, opened);
                stream = raced != null ? raced : opened;
            }
            send(stream, new AppMessage(CHAT_SEND, null,
                    new ChatSendBody(id, new Target(TargetKind.DIRECT, to), text))).get(15, TimeUnit.SECONDS);
        }

        private void readLoop() {
            while (running) {
                try {
                    if (!reading) {
                        resume.await(); // simulate an application that stops consuming
                    }
                    TransportEvent event = binding.transport().receive().toCompletableFuture().get();
                    if (!(event instanceof TransportEvent.MessageReceived m) || m.payload().length == 0
                            || m.payload()[0] == 1) {
                        continue;
                    }
                    AppMessage app = MessageCodec.decodeMessage(m.payload());
                    received.add(app);
                    if (app.type() == CHAT_DELIVER && app.body() instanceof ChatDeliverBody d
                            && d.target() != null && d.target().kind() == TargetKind.DIRECT) {
                        // Behave like the Client Agent: acknowledge the direct message to the server.
                        binding.transport().send(binding.peerId(), m.streamId(), UUID.randomUUID().toString(),
                                MessageCodec.encodeMessage(new AppMessage(CHAT_RECEIPT, null,
                                        new ChatReceiptBody(d.messageId(), user, ReceiptStatus.DELIVERED_TO_RECIPIENT))),
                                Instant.now().plusSeconds(15));
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    if (!running) {
                        return;
                    }
                }
            }
        }

        <T> List<T> bodies(AppMessage.MessageType type, Class<T> body) {
            List<T> out = new ArrayList<>();
            synchronized (received) {
                for (AppMessage m : received) {
                    if (m.type() == type && body.isInstance(m.body())) {
                        out.add(body.cast(m.body()));
                    }
                }
            }
            return out;
        }

        boolean seesUsers(int count) {
            List<PresenceUpdateBody> p = bodies(PRESENCE_UPDATE, PresenceUpdateBody.class);
            return !p.isEmpty() && p.get(p.size() - 1).users().size() == count;
        }

        long countDeliveries(Predicate<ChatDeliverBody> p) {
            return bodies(CHAT_DELIVER, ChatDeliverBody.class).stream().filter(p).count();
        }

        /** Clean logout over TLS, then local teardown. */
        void logout() throws Exception {
            running = false;
            heart.interrupt();
            identity.close();
            closeQuietly();
        }

        /** Vanish without telling the server (crash / cable pulled). */
        void vanish() {
            running = false;
            heart.interrupt();
            closeQuietly();
        }

        private void closeQuietly() {
            resume.countDown();
            reader.interrupt();
            try {
                binding.close();
            } catch (Exception ignored) {
                // best effort
            }
            try {
                channel.close();
            } catch (Exception ignored) {
                // best effort
            }
        }

        @Override
        public void close() {
            if (running) {
                vanish();
            }
        }
    }

    @Test
    void twentyRealUdpSessionsChatDisconnectReconnectAndSlowReceiverStaysBounded(@TempDir Path dir)
            throws Exception {
        var pki = ServerTestPki.create(dir);
        var serverTls = TlsContexts.serverContext(pki.keystore, ServerTestPki.KEYSTORE_PASSWORD.toCharArray(),
                "PKCS12");
        var connector = new TlsControlChannelFactory(ServerTwentyClientsTest.clientContext(pki.truststore),
                Duration.ofSeconds(8), Duration.ofSeconds(8));
        var settings = new Properties();
        settings.setProperty("server_bind_address", "127.0.0.1");
        settings.setProperty("server_tcp_port", "0");
        settings.setProperty("server_udp_port", "0");
        settings.setProperty("heartbeat_interval_ms", "500");
        settings.setProperty("session_timeout_ms", "3000");
        settings.setProperty("presence_coalesce_ms", "50");
        settings.setProperty("maintenance_interval_ms", "100");
        settings.setProperty("auth_max_concurrent", "8");
        settings.setProperty("outbound_window_per_session", String.valueOf(WINDOW));
        settings.setProperty("outbound_queue_per_session", String.valueOf(QUEUE));
        var config = ServerConfig.from(settings);
        var hasher = new PasswordHasher(new SecureRandom());
        var accounts = new ArrayList<Account>();
        for (int i = 1; i <= N; i++) {
            accounts.add(new Account(user(i), "User " + i, hasher.hash(PASSWORD.toCharArray(),
                    PasswordHasher.MIN_ITERATIONS), false));
        }
        var adapter = new ReliableUdpAdapter(config);
        var provider = new ServerSessionProvider();
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        Map<String, UdpClient> clients = new ConcurrentHashMap<>();
        try (var server = new StreamCollabServer(config, new AccountStore(accounts), hasher, serverTls, adapter,
                ServerClock.SYSTEM)) {
            server.sessions().addListener(new SessionListener() {
                @Override
                public void onSessionEnded(Session s, EndReason reason) {
                    endEvents.add(s.userId() + ":" + reason);
                }
            });
            server.start();
            var endpoint = new ServerEndpoint("localhost", server.controlPort());
            report.put("Environment", "real TLS + encrypted reliable UDP on loopback, one JVM, "
                    + Runtime.getRuntime().availableProcessors() + " CPU(s), Java " + System.getProperty("java.version"));
            report.put("Server limits", "heartbeat 500 ms, session timeout 3000 ms, outbound window " + WINDOW
                    + " + queue " + QUEUE + " per recipient");

            // ---- 1. twenty concurrent logins
            long t0 = System.nanoTime();
            List<Future<?>> logins = new ArrayList<>();
            AtomicInteger loginFailures = new AtomicInteger();
            for (int i = 1; i <= N; i++) {
                String u = user(i);
                logins.add(pool.submit(() -> {
                    var c = new UdpClient(u, provider, connector, endpoint);
                    try {
                        c.login();
                        clients.put(u, c);
                    } catch (Exception e) {
                        loginFailures.incrementAndGet();
                        throw new IllegalStateException(u + " login failed", e);
                    }
                    return null;
                }));
            }
            for (Future<?> f : logins) {
                f.get(60, TimeUnit.SECONDS);
            }
            long loginMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertEquals(N, server.sessions().activeSessions().size());
            assertEquals(N, adapter.installedPeerCount());
            for (UdpClient c : clients.values()) {
                await(() -> c.seesUsers(N), c.user + " sees 20 users", 15_000);
            }
            report.put("1. Logins", "attempted " + N + ", succeeded " + clients.size() + ", failed "
                    + loginFailures.get() + " (" + loginMs + " ms for all); every client's presence lists 20 users");

            // ---- 2. concurrent global + direct chat
            Map<String, String> directPairs = new LinkedHashMap<>();
            for (int i = 0; i < 10; i++) {
                directPairs.put(user(i + 2), user(12 + i % 9)); // Member 5 plan: user02..11 -> user12..20
            }
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> sends = new ArrayList<>();
            for (UdpClient c : clients.values()) {
                sends.add(pool.submit(() -> {
                    go.await();
                    c.sendGlobal("g-" + c.user, "global from " + c.user);
                    String to = directPairs.get(c.user);
                    if (to != null) {
                        c.sendDirect("d-" + c.user, to, "direct " + c.user + " -> " + to);
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : sends) {
                f.get(30, TimeUnit.SECONDS);
            }
            long globalDuplicates = 0;
            for (UdpClient c : clients.values()) {
                await(() -> c.countDeliveries(d -> d.target().kind() == TargetKind.GLOBAL) >= N - 1,
                        c.user + " receives 19 global messages", 20_000);
            }
            Thread.sleep(300); // allow any duplicate to surface before counting
            for (UdpClient c : clients.values()) {
                List<ChatDeliverBody> globals = c.bodies(CHAT_DELIVER, ChatDeliverBody.class).stream()
                        .filter(d -> d.target().kind() == TargetKind.GLOBAL).toList();
                long unique = globals.stream().map(ChatDeliverBody::messageId).distinct().count();
                globalDuplicates += globals.size() - unique;
                assertEquals(N - 1, unique, c.user + " unique global deliveries");
                assertTrue(globals.stream().noneMatch(d -> d.senderId().equals(c.user)), "no echo to sender");
            }
            assertEquals(0, globalDuplicates, "no duplicate global delivery");
            Map<String, Integer> expectedDirect = new HashMap<>();
            directPairs.values().forEach(to -> expectedDirect.merge(to, 1, Integer::sum));
            int misrouted = 0;
            for (UdpClient c : clients.values()) {
                int expected = expectedDirect.getOrDefault(c.user, 0);
                await(() -> c.countDeliveries(d -> d.target().kind() == TargetKind.DIRECT) >= expected,
                        c.user + " receives its direct messages", 20_000);
                for (ChatDeliverBody d : c.bodies(CHAT_DELIVER, ChatDeliverBody.class)) {
                    if (d.target().kind() == TargetKind.DIRECT && !d.text().endsWith("-> " + c.user)) {
                        misrouted++;
                    }
                }
                assertEquals(expected, c.countDeliveries(d -> d.target().kind() == TargetKind.DIRECT),
                        c.user + " direct deliveries");
            }
            assertEquals(0, misrouted, "a direct message reached someone else");
            int deliveredReceipts = 0;
            for (var pair : directPairs.entrySet()) {
                UdpClient sender = clients.get(pair.getKey());
                String id = "d-" + sender.user;
                await(() -> sender.bodies(CHAT_RECEIPT, ChatReceiptBody.class).stream().anyMatch(r ->
                                r.messageId().equals(id) && r.status() == ReceiptStatus.DELIVERED_TO_RECIPIENT
                                        && pair.getValue().equals(r.recipientId())),
                        sender.user + " gets DELIVERED_TO_RECIPIENT", 20_000);
                deliveredReceipts++;
            }
            report.put("2. Concurrent chat", N + " global messages sent at once -> " + (N * (N - 1))
                    + " deliveries expected, each client got exactly 19 unique (duplicates " + globalDuplicates
                    + "); 10 direct messages user02..user11 -> user12..user20: each only at its recipient (misrouted "
                    + misrouted + "), " + deliveredReceipts + "/10 DELIVERED_TO_RECIPIENT receipts");

            // ---- 3. concurrent disconnect while the others keep chatting
            Map<String, String> oldSessionIds = new HashMap<>();
            for (String u : List.of(user(5), user(10), user(15), user(20))) {
                oldSessionIds.put(u, clients.get(u).sessionId);
            }
            CountDownLatch cut = new CountDownLatch(1);
            List<Future<?>> chaos = new ArrayList<>();
            chaos.add(pool.submit(() -> { cut.await(); clients.get(user(5)).logout(); return null; }));
            chaos.add(pool.submit(() -> { cut.await(); clients.get(user(15)).logout(); return null; }));
            chaos.add(pool.submit(() -> { cut.await(); clients.get(user(10)).vanish(); return null; }));
            chaos.add(pool.submit(() -> { cut.await(); clients.get(user(20)).vanish(); return null; }));
            for (int i = 1; i <= 4; i++) {
                UdpClient c = clients.get(user(i));
                chaos.add(pool.submit(() -> {
                    cut.await();
                    for (int k = 0; k < 5; k++) {
                        c.sendGlobal("during-" + c.user + "-" + k, "during disconnect " + k);
                    }
                    return null;
                }));
            }
            long cutAt = System.nanoTime();
            cut.countDown();
            for (Future<?> f : chaos) {
                f.get(30, TimeUnit.SECONDS);
            }
            await(() -> server.sessions().activeSessions().size() == N - 4, "server keeps 16 sessions", 15_000);
            long cleanupMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cutAt);
            await(() -> adapter.installedPeerCount() == N - 4, "UDP peers of ended sessions released", 10_000);
            List<String> remaining = new ArrayList<>();
            for (int i = 1; i <= N; i++) {
                if (i % 5 != 0) {
                    remaining.add(user(i));
                }
            }
            for (String u : remaining) {
                UdpClient c = clients.get(u);
                await(() -> c.seesUsers(N - 4), u + " sees 16 users", 15_000);
                await(() -> c.countDeliveries(d -> d.text().startsWith("during disconnect")) >= (c.user.compareTo(user(4)) <= 0 ? 15 : 20),
                        u + " receives messages sent during the disconnect", 20_000);
            }
            String endedReasons = endEvents.stream().filter(e -> oldSessionIds.containsKey(e.split(":")[0]))
                    .sorted().toList().toString();
            assertTrue(endEvents.contains(user(5) + ":LOGOUT") && endEvents.contains(user(15) + ":LOGOUT"),
                    endedReasons);
            for (String u : List.of(user(10), user(20))) {
                assertTrue(endEvents.contains(u + ":HEARTBEAT_TIMEOUT") || endEvents.contains(u + ":TRANSPORT_TIMEOUT"),
                        endedReasons);
            }
            UdpClient a1 = clients.get(user(1));
            a1.sendDirect("to-offline", user(10), "are you there?");
            await(() -> a1.bodies(CHAT_RECEIPT, ChatReceiptBody.class).stream().anyMatch(r ->
                    r.messageId().equals("to-offline") && r.status() == ReceiptStatus.FAILED), "DM to offline fails", 10_000);
            report.put("3. Concurrent disconnect", "user05/user15 logout + user10/user20 silent, while user01..04 sent 20 "
                    + "global messages; server ended " + endedReasons + " and kept 16 sessions after " + cleanupMs
                    + " ms; UDP peers 20 -> " + adapter.installedPeerCount() + "; all 16 remaining received every "
                    + "message sent during the disconnect and see 16 users; DM to offline user -> FAILED");

            // ---- 4. reconnect with fresh sessions, no restart
            List<Future<?>> again = new ArrayList<>();
            for (String u : oldSessionIds.keySet()) {
                again.add(pool.submit(() -> {
                    var c = new UdpClient(u, provider, connector, endpoint);
                    c.login();
                    clients.put(u, c);
                    return null;
                }));
            }
            for (Future<?> f : again) {
                f.get(60, TimeUnit.SECONDS);
            }
            for (String u : oldSessionIds.keySet()) {
                assertNotEquals(oldSessionIds.get(u), clients.get(u).sessionId, "fresh session for " + u);
            }
            await(() -> server.sessions().activeSessions().size() == N, "20 sessions again", 15_000);
            for (UdpClient c : clients.values()) {
                await(() -> c.seesUsers(N), c.user + " sees 20 users again", 15_000);
            }
            clients.get(user(20)).sendGlobal("back", "user20 is back");
            for (UdpClient c : clients.values()) {
                if (!c.user.equals(user(20))) {
                    await(() -> c.countDeliveries(d -> d.text().equals("user20 is back")) == 1,
                            c.user + " hears the reconnected user", 15_000);
                }
            }
            report.put("4. Reconnect", "4/4 accounts logged in again with new session IDs, 20 sessions, "
                    + "chat from a reconnected user reached all 19 others; server never restarted");

            // ---- 5. slow receiver: alive (heartbeats) but stops reading
            UdpClient slow = clients.get(user(20));
            Session slowSession = server.sessions().activeSessionForUser(user(20)).orElseThrow();
            slow.reading = false;
            int maxQueued = 0;
            int maxInFlight = 0;
            UdpClient flooder = clients.get(user(1));
            var floodTask = pool.submit(() -> {
                for (int k = 0; k < FLOOD; k++) {
                    flooder.sendGlobal("flood-" + k, "flood " + k);
                }
                return null;
            });
            while (!floodTask.isDone()) {
                maxQueued = Math.max(maxQueued, server.outbound().queued(slowSession));
                maxInFlight = Math.max(maxInFlight, server.outbound().inFlight(slowSession));
                Thread.sleep(2);
            }
            floodTask.get(60, TimeUnit.SECONDS);
            await(() -> !slowSession.isActive(), "slow receiver is disconnected", 20_000);
            String slowReason = endEvents.stream().filter(e -> e.startsWith(user(20) + ":")).reduce((x, y) -> y)
                    .orElse("?");
            assertTrue(maxQueued <= QUEUE && maxInFlight <= WINDOW, "bounded: queued " + maxQueued + ", in flight "
                    + maxInFlight);
            assertTrue(slowReason.endsWith("SLOW_CONSUMER") || slowReason.endsWith("TRANSPORT_TIMEOUT")
                    || slowReason.endsWith("HEARTBEAT_TIMEOUT"), slowReason);
            int healthy = 0;
            for (UdpClient c : clients.values()) {
                if (c == slow || c == flooder) {
                    continue;
                }
                await(() -> c.countDeliveries(d -> d.text().startsWith("flood ")) == FLOOD,
                        c.user + " receives all flood messages", 60_000);
                healthy++;
            }
            report.put("5. Slow receiver", "user20 stopped reading but kept heartbeating; user01 sent " + FLOOD
                    + " global messages. Server-side queue for user20 peaked at " + maxQueued + "/" + QUEUE
                    + " queued and " + maxInFlight + "/" + WINDOW + " in flight (never above the bound), then the session"
                    + " ended as " + slowReason.substring(slowReason.indexOf(':') + 1) + "; " + healthy
                    + "/18 other clients received all " + FLOOD + " messages");
            report.put("Server state at end", server.sessions().activeSessions().size() + " active sessions, "
                    + adapter.installedPeerCount() + " UDP peers, outbound refusals " + server.outbound().refusedCount()
                    + ", overloads " + server.outbound().overloadCount());
        } finally {
            clients.values().forEach(UdpClient::close);
            pool.shutdownNow();
            writeReport();
        }
    }

    private void writeReport() throws IOException {
        Path out = Path.of(System.getProperty("streamcollab.sessionsReport", "target/twenty-udp-sessions.md"));
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        StringBuilder sb = new StringBuilder("# Twenty real UDP sessions — run output\n\n");
        sb.append("- UTC: ").append(Instant.now()).append('\n');
        report.forEach((k, v) -> sb.append("- **").append(k).append("**: ").append(v).append('\n'));
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String user(int i) {
        return String.format("user%02d", i);
    }

    private static void await(BooleanSupplier condition, String what, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out: " + what);
            }
            Thread.sleep(10);
        }
    }
}
