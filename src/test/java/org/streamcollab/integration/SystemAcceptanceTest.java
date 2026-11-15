package org.streamcollab.integration;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.streamcollab.client.httpbridge.MiniJson;
import java.nio.file.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.streamcollab.client.app.*;
import org.streamcollab.client.connection.TlsControlChannelFactory;
import org.streamcollab.fixtures.ImpairedDatagramIo;
import org.streamcollab.shared.congestion.CubicController;
import org.streamcollab.server.app.*;
import org.streamcollab.server.auth.*;
import org.streamcollab.server.sessions.ServerClock;
import static org.junit.jupiter.api.Assertions.*;
import static org.streamcollab.integration.ClientAgentIntegrationCheck.*;
import static org.streamcollab.integration.ServerEncryptedChatTest.*;

/** Real HTTP, TLS, encrypted UDP, disk-backed files, controller and server relay. */
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class SystemAcceptanceTest {
    @Test void filesAndChatAcrossReproducibleNetworkFaults(@TempDir Path dir) throws Exception {
        var pki = ServerTestPki.create(dir);
        var tls = TlsContexts.serverContext(pki.keystore, ServerTestPki.KEYSTORE_PASSWORD.toCharArray(), "PKCS12");
        var connector = new TlsControlChannelFactory(ServerTwentyClientsTest.clientContext(pki.truststore),
                Duration.ofSeconds(5), Duration.ofSeconds(5));
        var props = new Properties();
        props.setProperty("server_bind_address", "127.0.0.1");
        props.setProperty("server_tcp_port", "0");
        props.setProperty("server_udp_port", "0");
        var config = ServerConfig.from(props);
        var hasher = new PasswordHasher(new SecureRandom());
        var accounts = new ArrayList<Account>();
        for (var name : List.of("alice", "bob"))
            accounts.add(new Account(name, name, hasher.hash("test-password".toCharArray(), PasswordHasher.MIN_ITERATIONS), false));
        long seed = Long.getLong("streamcollab.seed", 20261115L);
        StringBuilder report = new StringBuilder("# System acceptance\n\n");
        report.append("Java ").append(System.getProperty("java.version")).append(", ")
                .append(System.getProperty("os.name")).append(", seed ").append(seed).append("\n\n");
        report.append("Real loopback HTTP/TLS/UDP with CUBIC and disk-backed file service.\n\n");
        double[][] profiles = {{0,0,0,0}, {.05,0,0,0}, {0,50,0,0}, {0,0,.03,0}, {0,0,0,.05}, {.05,50,.02,.03}};
        String[] names = {"baseline","loss","delay","duplicate","reorder","combined"};
        for (int i = 0; i < profiles.length; i++) {
            String scenario = names[i];
            var values = profiles[i];
            var stats = new ImpairedDatagramIo.Stats();
            var profile = new ImpairedDatagramIo.Profile(values[0], (int)values[1], values[2], values[3], seed + i * 100);
            var adapter = new ReliableUdpAdapter(config,
                    (socket, limit) -> new ImpairedDatagramIo(socket, limit, profile, stats), peer -> new CubicController());
            var clientProfile = new ImpairedDatagramIo.Profile(values[0], (int)values[1], values[2], values[3], seed + i * 100 + 1);
            var provider = new ServerSessionProvider(
                    (socket, limit) -> new ImpairedDatagramIo(socket, limit, clientProfile, stats), peer -> new CubicController());
            try (var server = new StreamCollabServer(config, new AccountStore(accounts), tls, adapter, ServerClock.SYSTEM);
                 var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                 var alice = new ClientAgent(provider, connector, 0, Duration.ofSeconds(2), Duration.ofSeconds(10));
                 var bob = new ClientAgent(provider, connector, 0, Duration.ofSeconds(2), Duration.ofSeconds(10))) {
                server.start();
                http = client;
                for (var entry : Map.of("alice", alice, "bob", bob).entrySet()) {
                    assertEquals(202, request(entry.getValue(), "/api/login", Map.of("username", entry.getKey(),
                            "password", "test-password", "server_host", "localhost",
                            "server_tcp_port", server.controlPort())).statusCode());
                    await(() -> "ONLINE".equals(data(entry.getValue()).get("connection_state")), "Login on " + scenario);
                }
                int[] sizes = i == 0 ? new int[]{0, 32767, 32768, 32769} : new int[]{65537};
                for (int size : sizes) {
                    byte[] original = new byte[size];
                    new Random(seed + size).nextBytes(original);
                    String id = offerFile(alice, client, original, "offer-" + size, "binary-" + size + ".bin");
                    await(() -> "OFFERED".equals(transferState(bob, id)), "File offer");
                    assertEquals(200, request(bob, "/api/transfers/" + id + "/accept", Map.of()).statusCode());
                    assertEquals(202, request(alice, "/api/messages", Map.of("request_id","chat-" + size,
                            "text", "chat-" + size, "target", Map.of("kind","DIRECT","user_id","bob"))).statusCode());
                    await(() -> records(bob, "recent_received").stream().anyMatch(m -> ("chat-" + size).equals(m.get("text"))),
                            "Chat during file transmission");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                    while (!"COMPLETED".equals(transferState(alice, id)) && System.nanoTime() < deadline) {
                        assertNotEquals("FAILED", transferState(alice, id), "Sender failed in " + names[i]);
                        Thread.sleep(50);
                    }
                    assertEquals("COMPLETED", transferState(alice, id));
                    assertEquals("COMPLETED", transferState(bob, id));
                    var received = download(bob, client, "/api/transfers/" + id);
                    assertEquals(200, received.statusCode());
                    assertArrayEquals(original, received.body());
                    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(received.body()));
                    report.append("- ").append(names[i]).append(" size=").append(size).append(" SHA-256=").append(hash).append(" PASS\n");
                }
                if (i == 0) largeFile(alice, bob, client, dir, report);
                assertTrue(stats.errors.isEmpty(), stats.errors.toString());
                assertEquals(0, stats.overflow.get());
                assertTrue(stats.peakQueued.get() <= 256);
                if (values[0] > 0) assertTrue(stats.dropped.get() > 0);
                if (values[2] > 0) assertTrue(stats.duplicated.get() > 0);
                if (values[3] > 0) assertTrue(stats.reordered.get() > 0);
                report.append("  - profile=").append(profile).append(", sent=").append(stats.sent.get())
                        .append(", dropped=").append(stats.dropped.get()).append(", duplicates=").append(stats.duplicated.get())
                        .append(", reordered=").append(stats.reordered.get()).append(", peak_queue=").append(stats.peakQueued.get()).append("\n");
            }
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/system-acceptance.md"), report);
    }
    private static void largeFile(ClientAgent alice, ClientAgent bob, HttpClient client,
                                  Path dir, StringBuilder report) throws Exception {
        Path source = dir.resolve("large-source.bin");
        byte[] block = new byte[32768];
        new Random(123).nextBytes(block);
        try (var out = Files.newOutputStream(source)) {
            for (int i = 0; i < 3200; i++) out.write(block);
        }
        var uploaded = client.send(fileRequest(alice, "/api/uploads").timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofFile(source)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, uploaded.statusCode(), uploaded.body());
        String upload = (String)MiniJson.obj(MiniJson.object(uploaded.body()).get("data")).get("upload_id");
        var offered = request(alice, "/api/transfers", Map.of("request_id", "large", "upload_id", upload,
                "recipient_id", "bob", "filename", "large.bin"));
        assertEquals(202, offered.statusCode(), offered.body());
        String id = (String)MiniJson.obj(MiniJson.object(offered.body()).get("data")).get("transfer_id");
        await(() -> "OFFERED".equals(transferState(bob, id)), "Large file offer");
        assertEquals(200, request(bob, "/api/transfers/" + id + "/accept", Map.of()).statusCode());
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        while (!"COMPLETED".equals(transferState(alice, id)) && System.nanoTime() < deadline) {
            assertNotEquals("FAILED", transferState(alice, id), "Large file failed");
            Thread.sleep(100);
        }
        assertEquals("COMPLETED", transferState(alice, id));
        Path destination = dir.resolve("large-received.bin");
        var received = client.send(fileRequest(bob, "/api/transfers/" + id + "/download")
                .timeout(Duration.ofMinutes(2)).build(), HttpResponse.BodyHandlers.ofFile(destination));
        assertEquals(200, received.statusCode());
        assertEquals(104857600, Files.size(destination));
        assertEquals(-1, Files.mismatch(source, destination));
        var hash = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(destination)) {
            int n;
            while ((n = input.read(block)) != -1) hash.update(block, 0, n);
        }
        report.append("- baseline size=104857600 SHA-256=").append(HexFormat.of().formatHex(hash.digest()))
                .append(" PASS (streamed HTTP upload/download and disk comparison)\n");
    }

}
