package org.streamcollab.unit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamcollab.client.files.FilePort;
import org.streamcollab.client.files.FileService;
import org.streamcollab.client.files.TransferSnapshot;
import org.streamcollab.server.app.WireMapping;
import org.streamcollab.server.routing.FileRelay;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.OutboundSender;
import org.streamcollab.server.routing.Router;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.FileOfferBody;
import org.streamcollab.shared.protocol.MessageCodec;
import static org.junit.jupiter.api.Assertions.*;

/** In-memory application integration using the real shared offer sender identity.
 * This does not exercise encrypted UDP or the browser/HTTP bridge. */
class FileRelayCompatibilityTest {
    @TempDir Path root;

    private static FilePort clientPort(Router router, Session session) {
        return new FilePort() {
            @Override public CompletionStage<Void> control(String id, String recipient, AppMessage message) {
                router.routeNow(session, WireMapping.fromShared(MessageCodec.decodeMessage(MessageCodec.encodeMessage(message))));
                return CompletableFuture.completedFuture(null);
            }
            @Override public CompletionStage<Void> chunk(String id, byte[] bytes) {
                router.routeNow(session, WireMapping.fromChunk(bytes));
                return CompletableFuture.completedFuture(null);
            }
            @Override public void close(String id) { /* Network stream lifecycle tested separately. */ }
        };
    }

    @Test void bothFileServicesRoundTripThroughExistingRelayAndWireMapping() throws Exception {
        for (int size : new int[]{0, 32769}) {
            var clock = new ServerTestSupport.ManualClock();
            var sessions = ServerTestSupport.sessionManager(clock);
            var alice = ServerTestSupport.online(sessions, "alice", 1);
            var bob = ServerTestSupport.online(sessions, "bob", 2);
            var recorded = new ServerTestSupport.RecordingPort();
            var relay = new FileRelay(sessions, new OutboundSender(recorded, 16, 16), clock,
                    new FileRelay.Limits(100L * 1024 * 1024, 65536 - 155, 255, 5, 10,
                            1024 * 1024, 16, 1000, 120000, 60000, 60000, 100));
            var router = new Router(null, relay);
            byte[] bytes = new byte[size]; new Random(31).nextBytes(bytes);
            Path source = Files.write(root.resolve("source-" + size), bytes);
            try (var a = new FileService("alice", root, clientPort(router, alice));
                 var b = new FileService("bob", root, clientPort(router, bob))) {
                String id = a.offer("bob", source).toCompletableFuture().get(5, TimeUnit.SECONDS);
                var offer = recorded.all().get(0);
                var notice = (Messages.FileOfferNotice) offer.message();
                var shared = (WireMapping.Shared) WireMapping.encode(notice, "bob");
                var decoded = MessageCodec.decodeMessage(MessageCodec.encodeMessage(shared.message()));
                var decodedOffer = (FileOfferBody) decoded.body();
                assertEquals("alice", decodedOffer.senderId());
                assertEquals("bob", decoded.recipientId());
                b.incomingOffer(decodedOffer.senderId(), decodedOffer);
                b.accept(id).toCompletableFuture().get();
                int consumed = 1;
                CompletionStage<Void> sending = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (a.snapshot(id).state() != TransferSnapshot.State.COMPLETED && System.nanoTime() < deadline) {
                    var messages = recorded.all();
                    if (consumed == messages.size()) { Thread.sleep(1); continue; }
                    var next = messages.get(consumed++);
                    var target = next.target().userId().equals("alice") ? a : b;
                    var encoded = WireMapping.encode(next.message(), next.target().userId());
                    if (encoded instanceof WireMapping.Chunk chunk) target.incomingChunk(chunk.payload());
                    else {
                        var message = MessageCodec.decodeMessage(MessageCodec.encodeMessage(((WireMapping.Shared) encoded).message()));
                        var handled = target.incomingControl(id, message);
                        if (message.type() == AppMessage.MessageType.FILE_ACCEPT) sending = handled;
                        else handled.toCompletableFuture().get(5, TimeUnit.SECONDS);
                    }
                }
                assertEquals(TransferSnapshot.State.COMPLETED, a.snapshot(id).state());
                assertNotNull(sending); sending.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertArrayEquals(bytes, Files.readAllBytes(b.download(id)));
                assertEquals("COMPLETED", relay.get(id).orElseThrow().state().name());
            }
        }
    }
}
