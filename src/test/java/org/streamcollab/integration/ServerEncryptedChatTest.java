package org.streamcollab.integration;

import java.nio.file.Path;
import org.streamcollab.shared.congestion.AimdController;
import java.net.*;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.internal.DatagramIo;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.transport.*;
import org.streamcollab.client.connection.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import static org.streamcollab.shared.models.AppMessage.MessageType.*;
import org.streamcollab.shared.security.*;
import org.streamcollab.server.sessions.*;
import java.util.concurrent.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamcollab.client.app.*;
import org.streamcollab.client.connection.TlsControlChannelFactory;
import org.streamcollab.client.httpbridge.MiniJson;
import org.streamcollab.server.app.*;
import org.streamcollab.server.auth.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.streamcollab.integration.ClientAgentIntegrationCheck.*;

@org.junit.jupiter.api.Timeout(90)
class ServerEncryptedChatTest {
    @Test void twoAgentsExchangeChatThroughTheTeamServer(@TempDir Path dir) throws Exception {
        var pki = ServerTestPki.create(dir);
        var serverTls = TlsContexts.serverContext(pki.keystore, ServerTestPki.KEYSTORE_PASSWORD.toCharArray(), "PKCS12");
        var connector = new TlsControlChannelFactory(ServerTwentyClientsTest.clientContext(pki.truststore),
                Duration.ofSeconds(4), Duration.ofSeconds(4));
        var settings = new Properties();
        settings.setProperty("server_bind_address", "127.0.0.1");
        settings.setProperty("server_tcp_port", "0");
        settings.setProperty("server_udp_port", "0");
        settings.setProperty("heartbeat_interval_ms", "250");
        var config = ServerConfig.from(settings);
        var hasher = new PasswordHasher(new SecureRandom());
        var accounts = new ArrayList<Account>();
        for (var name : List.of("alice", "bob"))
            accounts.add(new Account(name, name, hasher.hash("test-password".toCharArray(), PasswordHasher.MIN_ITERATIONS), false));
        var provider = ServiceLoader.load(ClientSessionProvider.class).findFirst().orElseThrow();
        var lostBindReply = new AtomicBoolean();
        var serverControllers = new ConcurrentHashMap<String, ObservedAimd>();
        var adapter = new ReliableUdpAdapter(config, (socket, limit) -> new DatagramIo(socket, limit) {
            @Override public void send(byte[] bytes, SocketAddress target) throws IOException {
                // Drop one authenticated bootstrap reply, without inspecting its plaintext.
                if (PacketHeader.fromBytes(bytes).packetType() == PacketType.CONTROL.getValue()
                        && lostBindReply.compareAndSet(false, true)) return;
                super.send(bytes, target);
            }
        }, peer -> {
            var controller = new ObservedAimd();
            assertNull(serverControllers.putIfAbsent(peer, controller), "Each session gets its own controller");
            return controller;
        });
        try (var server = new StreamCollabServer(config, new AccountStore(accounts), serverTls, adapter,
                    org.streamcollab.server.sessions.ServerClock.SYSTEM);
             var httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
             var alice = new ClientAgent(provider, connector, 0, Duration.ofSeconds(30), Duration.ofSeconds(90));
             var bob = new ClientAgent(provider, connector, 0, Duration.ofSeconds(30), Duration.ofSeconds(90))) {
            server.start();
            http = httpClient;
            for (var client : Map.of("alice", alice, "bob", bob).entrySet()) {
                var response = request(client.getValue(), "/api/login", Map.of("username",client.getKey(),
                        "password","test-password","server_host","localhost","server_tcp_port",server.controlPort()));
                assertEquals(202, response.statusCode());
                await(() -> "ONLINE".equals(data(client.getValue()).get("connection_state")), "Real TLS login and encrypted bind");
            }
            assertTrue(lostBindReply.get());
            assertEquals(2, server.sessions().activeSessions().size());
            var session = server.sessions().activeSessionForUser("alice").orElseThrow();
            long lastSeen = session.lastSeenNanos();
            await(() -> session.lastSeenNanos() > lastSeen, "Idle agent follows the negotiated heartbeat interval");
            var response = request(alice, "/api/messages", Map.of("request_id","dm-1","text","hello Bob",
                    "target",Map.of("kind","DIRECT","user_id","bob")));
            assertEquals(202, response.statusCode());
            String id = (String)MiniJson.obj(MiniJson.object(response.body()).get("data")).get("message_id");
            await(() -> "DELIVERED_TO_RECIPIENT".equals(status(alice,id)), "Server relayed Bob's delivery receipt");
            var deliveries = records(bob, "recent_received");
            assertEquals(1, deliveries.size());
            assertEquals("hello Bob", deliveries.getFirst().get("text"));
            assertEquals("alice", deliveries.getFirst().get("conversation_peer_id"));
            request(alice, "/api/messages", Map.of("request_id","global-1","text","hello all",
                    "target",Map.of("kind","GLOBAL")));
            await(() -> records(bob,"recent_received").size() == 2, "Global chat arrived after direct chat");
            filesThroughHttp(alice, bob, httpClient, server);
            assertEquals(200, request(bob, "/api/logout", Map.of()).statusCode());
            await(() -> server.sessions().activeSessionForUser("bob").isEmpty(), "Logout releases the UDP session");
            request(alice, "/api/logout", Map.of());
            await(() -> server.sessions().activeSessions().isEmpty(), "Both sessions ended");
            fileLossWhileChatting(server, connector);
            assertEquals(5, serverControllers.size(), "Relogin creates fresh per-session controllers");
            assertTrue(serverControllers.values().stream().allMatch(c -> c.sent.get() > 0 && c.acks.get() > 0));
            assertTrue(serverControllers.values().stream().allMatch(c -> c.violations.isEmpty()));
        }
    }
    private static void filesThroughHttp(ClientAgent alice, ClientAgent bob, HttpClient client, StreamCollabServer server) throws Exception {
        byte[] original = new byte[32769];
        new Random(17).nextBytes(original);
        String cursor = (String) data(bob).get("cursor");
        String id = offerFile(alice, client, original, "file-1", "bản thử.bin");
        String path = "/api/transfers/" + id;
        await(() -> "OFFERED".equals(transferState(bob, id)), "Bob sees incoming file offer");
        var events = request(bob, "/api/events?after=" + cursor, null);
        assertEquals(200, events.statusCode());
        assertTrue(events.body().contains("FILE_OFFERED") && events.body().contains(id));
        assertEquals(409, download(bob, client, path).statusCode());
        assertEquals(200, request(bob, path + "/accept", Map.of()).statusCode());
        await(() -> "COMPLETED".equals(transferState(bob, id)), "Bob verified the file");
        await(() -> "COMPLETED".equals(transferState(alice, id)), "Alice received completion");
        var received = download(bob, client, path);
        assertEquals(200, received.statusCode());
        assertArrayEquals(original, received.body());
        assertTrue(received.headers().firstValue("content-disposition").orElseThrow().startsWith("attachment;"));
        assertEquals(409, download(alice, client, path).statusCode());

        String rejected = offerFile(alice, client, new byte[0], "file-2", "empty.txt");
        await(() -> "OFFERED".equals(transferState(bob, rejected)), "Bob sees second offer");
        assertEquals(200, request(bob, "/api/transfers/" + rejected + "/reject", Map.of()).statusCode());
        await(() -> "REJECTED".equals(transferState(alice, rejected)), "Alice sees rejection");

        String cancelled = offerFile(alice, client, new byte[1], "file-3", "cancel.bin");
        await(() -> "OFFERED".equals(transferState(bob, cancelled)), "Bob sees third offer");
        assertEquals(200, request(alice, "/api/transfers/" + cancelled + "/cancel", Map.of()).statusCode());
        await(() -> "CANCELLED".equals(transferState(bob, cancelled)), "Bob sees cancellation");

        String interrupted = offerFile(alice, client, new byte[1], "file-4", "disconnect.bin");
        await(() -> "OFFERED".equals(transferState(bob, interrupted)), "Bob sees fourth offer");
        var bobSession = server.sessions().activeSessionForUser("bob").orElseThrow();
        assertTrue(server.sessions().expire(bobSession.sessionId(), EndReason.TRANSPORT_TIMEOUT));
        await(() -> "RECONNECTING".equals(data(bob).get("connection_state")), "Bob detects session loss");
        assertEquals("FAILED", transferState(bob, interrupted));
        assertEquals(401, download(bob, client, path).statusCode());
        assertEquals(202, request(bob, "/api/login", Map.of("username", "bob", "password", "test-password",
                "server_host", "localhost", "server_tcp_port", server.controlPort())).statusCode());
        await(() -> "ONLINE".equals(data(bob).get("connection_state")), "Bob signs in again");
        assertTrue(records(bob, "transfers").isEmpty());
        assertEquals(404, download(bob, client, path).statusCode());
        assertEquals(202, request(alice, "/api/messages", Map.of("request_id", "after-relogin",
                "text", "Welcome back", "target", Map.of("kind", "DIRECT", "user_id", "bob"))).statusCode());
        await(() -> records(bob, "recent_received").stream().anyMatch(m -> "Welcome back".equals(m.get("text"))),
                "Bob receives chat in the fresh session");
    }

    private static String offerFile(ClientAgent agent, HttpClient client, byte[] bytes, String requestId,
                                    String name) throws Exception {
        var upload = client.send(fileRequest(agent, "/api/uploads")
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, upload.statusCode(), upload.body());
        String uploadId = (String) MiniJson.obj(MiniJson.object(upload.body()).get("data")).get("upload_id");
        var command = Map.of("upload_id", uploadId, "request_id", requestId, "recipient_id", "bob", "filename", name);
        var offered = request(agent, "/api/transfers", command);
        assertEquals(202, offered.statusCode(), offered.body());
        assertEquals(offered.body(), request(agent, "/api/transfers", command).body(), "Offer retry is idempotent");
        return (String) MiniJson.obj(MiniJson.object(offered.body()).get("data")).get("transfer_id");
    }

    private static HttpRequest.Builder fileRequest(ClientAgent agent, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + agent.port() + path))
                .timeout(Duration.ofSeconds(15)).header("X-Agent-Token", agent.tokenForTrustedLauncher());
    }

    private static HttpResponse<byte[]> download(ClientAgent agent, HttpClient client, String path) throws Exception {
        return client.send(fileRequest(agent, path + "/download").build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static Object transferState(ClientAgent agent, String id) {
        return records(agent, "transfers").stream().filter(t -> id.equals(t.get("transfer_id")))
                .map(t -> t.get("state")).findFirst().orElse(null);
    }

    // Use the transport API directly so file relay can be tested before the file UI is available.
    private static void fileLossWhileChatting(StreamCollabServer server, TlsControlChannelFactory connector) throws Exception {
        var endpoint = new ServerEndpoint("localhost",server.controlPort());
        var blockedStream = new AtomicInteger(-1);
        var dropped = new CountDownLatch(1);
        var controller = new ObservedAimd();
        var provider = new ServerSessionProvider((socket, limit) -> new DatagramIo(socket, limit) {
            @Override public void send(byte[] wire, SocketAddress destination) throws IOException {
                var h = PacketHeader.fromBytes(wire);
                if (h.packetType() == PacketType.DATA.getValue() && h.streamId() == blockedStream.get()
                        && h.streamSequence() == 1) {
                    dropped.countDown();
                    return;
                }
                super.send(wire, destination);
            }
        }, peer -> controller);
        var normal = new ServerSessionProvider();
        try (var ca = connector.connect(endpoint); var cb = connector.connect(endpoint);
             var alice = new LoginCredentials("alice", "test-password".toCharArray());
             var bob = new LoginCredentials("bob", "test-password".toCharArray());
             var ia = provider.authenticate(endpoint,ca,alice); var ib = normal.authenticate(endpoint,cb,bob);
             var a = provider.bind(endpoint,ca,ia); var b = normal.bind(endpoint,cb,ib)) {
            int file = a.transport().openStream("server", ReliableTransport.StreamPurpose.FILE).toCompletableFuture().get(5,TimeUnit.SECONDS);
            int chat = a.transport().openStream("server", ReliableTransport.StreamPurpose.CHAT).toCompletableFuture().get(5,TimeUnit.SECONDS);
            byte[] original = new byte[4096];
            new Random(9).nextBytes(original);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
            var offer = new AppMessage(FILE_OFFER,null,new FileOfferBody("t1","test.bin",4096,4096,hash),"bob");
            send(a,file,offer);
            var offered = next(b,FILE_OFFER);
            assertEquals("alice", ((FileOfferBody)MessageCodec.decodeMessage(offered.payload()).body()).senderId());
            send(b,offered.streamId(),new AppMessage(FILE_ACCEPT,null,new FileAcceptBody("t1")));
            next(a,FILE_ACCEPT);
            blockedStream.set(file);
            var chunk = a.transport().send("server",file,"binary", FileChunkCodec.encode(
                    new FileChunkBody("t1",0,0), original), Instant.now().plusSeconds(10)).toCompletableFuture();
            assertTrue(dropped.await(2,TimeUnit.SECONDS));
            send(a,chat,new AppMessage(CHAT_SEND,null,new ChatSendBody("chat1",new Target(TargetKind.GLOBAL,null),"still online")));
            assertEquals("still online",((ChatDeliverBody)MessageCodec.decodeMessage(next(b,CHAT_DELIVER).payload()).body()).text());
            assertFalse(chunk.isDone());
            blockedStream.set(-1);
            chunk.get(5,TimeUnit.SECONDS);
            var received = FileChunkCodec.decode(next(b,FILE_CHUNK).payload());
            assertArrayEquals(original,received.data());
            send(a,file,new AppMessage(FILE_FINISH,null,new FileFinishBody("t1")));
            next(b,FILE_FINISH);
            String computed = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(received.data()));
            send(b,offered.streamId(),new AppMessage(FILE_COMPLETE,null,new FileCompleteBody("t1",computed)));
            next(a,FILE_COMPLETE);
            assertTrue(controller.losses.get() > 0, "Missing fragment reaches the AIMD loss callback");
            assertTrue(controller.reductions.get() > 0, "Loss reduces the congestion window");
            assertTrue(controller.acks.get() > 0, "Successful sends reach the ACK callback");
            assertTrue(controller.sent.get() > 0);
            assertTrue(controller.violations.isEmpty(), controller.violations.toString());
        }
    }

    /** Observe real feedback without changing the AIMD budget or recovery decisions. */
    private static final class ObservedAimd implements TransportFeedback {
        private final AimdController delegate = new AimdController();
        private final Map<Long, Integer> outstanding = new HashMap<>();
        final AtomicInteger sent = new AtomicInteger();
        final AtomicInteger acks = new AtomicInteger();
        final AtomicInteger losses = new AtomicInteger();
        final AtomicInteger reductions = new AtomicInteger();
        final Queue<String> violations = new ConcurrentLinkedQueue<>();

        public int allowedBytes(long now, long inFlight) {
            long expected = outstanding.values().stream().mapToLong(Integer::longValue).sum();
            if (inFlight != expected) violations.add("In-flight bytes disagree with controller feedback");
            return delegate.allowedBytes(now, inFlight);
        }

        public void sent(Packet packet) {
            if (outstanding.put(packet.number(), packet.wireBytes()) != null)
                violations.add("Packet number reused");
            delegate.sent(packet);
            sent.incrementAndGet();
        }

        public void acknowledged(Packet packet, long receivedAt, boolean previouslyLost) {
            if (!previouslyLost) release(packet);
            delegate.acknowledged(packet, receivedAt, previouslyLost);
            acks.incrementAndGet();
        }

        public void lost(Packet packet) {
            release(packet);
            long before = delegate.congestionWindowBytes();
            delegate.lost(packet);
            if (delegate.congestionWindowBytes() < before) reductions.incrementAndGet();
            losses.incrementAndGet();
        }

        public void discarded(Packet packet) {
            release(packet);
            delegate.discarded(packet);
        }

        private void release(Packet packet) {
            if (!Objects.equals(outstanding.remove(packet.number()), packet.wireBytes()))
                violations.add("Packet accounted more than once");
        }

        public void pathReset() {
            outstanding.clear();
            delegate.pathReset();
        }
    }

    private static void send(ClientSessionProvider.Binding binding, int stream, AppMessage message) throws Exception {
        binding.transport().send("server",stream,UUID.randomUUID().toString(),MessageCodec.encodeMessage(message),
                Instant.now().plusSeconds(5)).toCompletableFuture().get(6, TimeUnit.SECONDS);
    }

    private static TransportEvent.MessageReceived next(ClientSessionProvider.Binding binding, AppMessage.MessageType type)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            var evt = binding.transport().receive().toCompletableFuture().get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
            if (evt instanceof TransportEvent.MessageReceived m) {
                byte[] data = m.payload();
                var actual = data[0] == 1 ? FILE_CHUNK : MessageCodec.decodeMessage(data).type();
                if (actual == type) return m;
            }
        }
    }

    @Test void bindingNeedsBothAuthenticationAndProof() throws Exception {
        var props = new Properties();
        props.setProperty("server_bind_address", "127.0.0.1");
        props.setProperty("server_udp_port", "0");
        var registry = new SessionManager(ServerClock.SYSTEM, new SecureRandom(),
                new SessionManager.Limits(2, 10_000, 2_000));
        var session = registry.create("alice","Alice",new InetSocketAddress("127.0.0.1",12345));
        byte[] material = UdpSessionCrypto.newSessionSecret();
        byte[] bindKey = session.bindKeyCopy();
        try (var adapter = new ReliableUdpAdapter(ServerConfig.from(props));
             var socket = new DatagramSocket();
             var client = UdpSessionCrypto.install(material, "bind:" + session.sessionId(), PeerRole.CLIENT)) {
            var proofRejected = new CountDownLatch(1);
            adapter.start(new TransportAdapter.InboundHandler() {
                public BindResult onBind(String id, InetSocketAddress source, String nonce, String proof) {
                    var result = registry.bindUdpEndpoint(id, source, nonce, proof);
                    if (!result.ok()) proofRejected.countDown();
                    return result;
                }
                public CompletionStage<Void> onMessage(String id, InetSocketAddress source, String stream,
                        org.streamcollab.server.routing.Messages.Inbound msg) { throw new AssertionError(); }
                public void onPeerTimedOut(String id) { }
            });
            adapter.installSessionKeys(session, material);
            assertThrows(IllegalStateException.class, () -> adapter.installSessionKeys(session, material));
            Arrays.fill(material, (byte)0);
            socket.connect(new InetSocketAddress("127.0.0.1", adapter.localPort(0)));
            socket.setSoTimeout(1500);
            var packets = new AuthenticatedDatagrams(session.wireSessionId(), client);
            String nonce = UUID.randomUUID().toString();
            var valid = new BindBody(session.sessionId(), nonce, BindingProof.compute(bindKey,session.sessionId(),nonce));
            var bad = new BindBody(session.sessionId(), nonce, "invalid");
            byte[] tampered = packets.sealBinding(0, MessageCodec.encodeMessage(
                    new AppMessage(AppMessage.MessageType.UDP_BIND,null,valid)));
            tampered[tampered.length-1] ^= 1;
            socket.send(new DatagramPacket(tampered,tampered.length));
            byte[] denied = packets.sealBinding(1, MessageCodec.encodeMessage(
                    new AppMessage(AppMessage.MessageType.UDP_BIND,null,bad)));
            socket.send(new DatagramPacket(denied,denied.length));
            assertTrue(proofRejected.await(2,TimeUnit.SECONDS));
            assertEquals(SessionState.AWAITING_BIND,session.state());
            byte[] accepted = packets.sealBinding(2, MessageCodec.encodeMessage(
                    new AppMessage(AppMessage.MessageType.UDP_BIND,null,valid)));
            socket.send(new DatagramPacket(accepted,accepted.length));
            for (;;) {
                var response = new DatagramPacket(new byte[1200],1200);
                socket.receive(response);
                var wire = Arrays.copyOf(response.getData(),response.getLength());
                if (PacketHeader.fromBytes(wire).packetType() == PacketType.CONTROL.getValue()) {
                    assertEquals(AppMessage.MessageType.UDP_BIND_OK,MessageCodec.decodeMessage(packets.openBinding(wire)).type());
                    break;
                }
            }
            assertTrue(session.isActive());
            adapter.closeSession(session, EndReason.LOGOUT);
        } finally { Arrays.fill(material,(byte)0); Arrays.fill(bindKey,(byte)0); }
    }

}
