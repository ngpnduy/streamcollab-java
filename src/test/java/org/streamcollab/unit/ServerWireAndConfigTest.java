package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.app.ControlFraming;
import org.streamcollab.server.app.Json;
import org.streamcollab.server.app.ServerConfig;
import org.streamcollab.server.app.WireMapping;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.ChatSend;
import org.streamcollab.server.routing.Messages.TargetKind;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas;
import org.streamcollab.shared.protocol.MessageCodec;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolLimits;

class ServerWireAndConfigTest {

    @Test
    void jsonRoundTripAndStrictness() throws Exception {
        Map<String, Object> m = Json.parseObject(
                "{\"a\":1,\"b\":\"x\\n\\u00e9\",\"c\":[true,null,-2.5],\"d\":{}}");
        assertEquals(1L, m.get("a"));
        assertEquals("x\né", m.get("b"));
        assertEquals(List.of(true, -2.5), ((List<?>) m.get("c")).stream().filter(java.util.Objects::nonNull).toList());
        assertEquals(m, Json.parseObject(Json.write(m)));

        for (String bad : List.of("{\"a\":1,\"a\":2}", "{\"a\":01}", "{\"a\":1} x", "{\"a\":\"\u0001\"}",
                "{\"a\":99999999999999999999}", "[" .repeat(40), "{\"a\":tru}", "")) {
            assertThrows(Json.ParseException.class, () -> Json.parse(bad), bad);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new Json.Obj(Json.parseObject("{\"x\":1}")).only("y"));
    }

    @Test
    void framingRejectsOversizedAndTruncatedFrames() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ControlFraming.writeFrame(bos, "{\"type\":\"PING\"}", 1024);
        assertEquals("{\"type\":\"PING\"}", ControlFraming.readFrame(new ByteArrayInputStream(bos.toByteArray()), 1024));
        assertNull(ControlFraming.readFrame(new ByteArrayInputStream(new byte[0]), 1024));

        byte[] huge = ByteBuffer.allocate(4).putInt(10_000_000).array();
        assertThrows(ControlFraming.FramingException.class,
                () -> ControlFraming.readFrame(new ByteArrayInputStream(huge), 1024));
        byte[] truncated = ByteBuffer.allocate(6).putInt(10).put((byte) 'a').put((byte) 'b').array();
        assertThrows(ControlFraming.FramingException.class,
                () -> ControlFraming.readFrame(new ByteArrayInputStream(truncated), 1024));
        byte[] badUtf8 = ByteBuffer.allocate(6).putInt(2).put((byte) 0xC3).put((byte) 0x28).array();
        assertThrows(ControlFraming.FramingException.class,
                () -> ControlFraming.readFrame(new ByteArrayInputStream(badUtf8), 1024));
    }

    /** Server records <-> shared MessageCodec/FileChunkCodec (decision D13, report item 06). */
    @Test
    void wireMappingRoundTripsThroughSharedCodec() {
        byte[] fromClient = ("{\"type\":\"CHAT_SEND\",\"body\":{\"message_id\":\"msg-1\","
                + "\"target\":{\"kind\":\"DIRECT\",\"user_id\":\"bob\"},\"text\":\"hi\"}}")
                .getBytes(StandardCharsets.UTF_8);
        ChatSend cs = (ChatSend) WireMapping.fromShared(MessageCodec.decodeMessage(fromClient));
        assertEquals(TargetKind.DIRECT, cs.target().kind());
        assertEquals("bob", cs.target().userId());

        byte[] spoof = ("{\"type\":\"CHAT_SEND\",\"body\":{\"message_id\":\"m\",\"target\":{\"kind\":\"GLOBAL\"},"
                + "\"text\":\"x\",\"sender_id\":\"admin\"}}").getBytes(StandardCharsets.UTF_8);
        assertThrows(ProtocolException.class, () -> MessageCodec.decodeMessage(spoof),
                "clients cannot supply sender_id");

        byte[] offer = ("{\"type\":\"FILE_OFFER\",\"recipient_id\":\"bob\",\"body\":{\"transfer_id\":\"t1\","
                + "\"filename\":\"a.txt\",\"size_bytes\":3,\"chunk_size\":1200,\"sha256\":\"" + "A".repeat(64)
                + "\"}}").getBytes(StandardCharsets.UTF_8);
        Messages.FileOffer fo = (Messages.FileOffer) WireMapping.fromShared(MessageCodec.decodeMessage(offer));
        assertEquals("bob", fo.recipientId(), "routing envelope = top-level recipient_id");

        Instant t = Instant.parse("2026-11-08T00:00:00Z");
        List<Messages.Outbound> outbound = List.of(
                new Messages.ChatDeliver("alice:m1", "alice", Messages.Target.global(), "hi", t),
                new Messages.ChatReceipt("m1", "bob", Messages.ChatStatus.DELIVERED_TO_RECIPIENT, null),
                new Messages.ChatReceipt("m2", null, Messages.ChatStatus.FAILED, ErrorCode.PEER_OFFLINE),
                new Messages.PresenceUpdate(3, List.of(new Messages.UserEntry("alice", "Alice", "ONLINE"))),
                new Messages.HeartbeatAck(42, t),
                new Messages.FileOfferNotice("t1", "alice", "a.txt", 3, 1200, "a".repeat(64)),
                new Messages.FileAccept("t1"),
                new Messages.FileReject("t1", null),
                new Messages.FileFinish("t1"),
                new Messages.FileComplete("t1", "a".repeat(64)),
                new Messages.FileCancel("t1", "PEER_OFFLINE"));
        for (Messages.Outbound m : outbound) {
            WireMapping.Encoded e = WireMapping.encode(m, "bob");
            assertTrue(e instanceof WireMapping.Shared, m.toString());
            AppMessage app = ((WireMapping.Shared) e).message();
            AppMessage back = MessageCodec.decodeMessage(MessageCodec.encodeMessage(app));
            assertEquals(app.type(), back.type());
            assertEquals(app.body(), back.body(), m.toString());
        }
        AppMessage deliver = ((WireMapping.Shared) WireMapping.encode(outbound.get(0), "bob")).message();
        assertEquals(t.toEpochMilli(), ((MessageSchemas.ChatDeliverBody) deliver.body()).serverTime());
        assertEquals(MessageSchemas.TargetKind.GLOBAL, ((MessageSchemas.ChatDeliverBody) deliver.body()).target().kind());
        var direct = (WireMapping.Shared) WireMapping.encode(
                new Messages.ChatDeliver("alice:m2", "alice", Messages.Target.direct("bob"), "hi", t), "bob");
        var decodedDirect = MessageCodec.decodeMessage(MessageCodec.encodeMessage(direct.message()));
        assertEquals(new MessageSchemas.Target(MessageSchemas.TargetKind.DIRECT, "bob"),
                ((MessageSchemas.ChatDeliverBody) decodedDirect.body()).target());
        AppMessage fwd = ((WireMapping.Shared) WireMapping.encode(outbound.get(5), "bob")).message();
        assertEquals("bob", fwd.recipientId());

        byte[] data = {1, 2, 3};
        WireMapping.Encoded chunk = WireMapping.encode(new Messages.FileChunk("t1", 0, 0, data), "bob");
        Messages.FileChunk decoded = WireMapping.fromChunk(((WireMapping.Chunk) chunk).payload());
        assertArrayEquals(data, decoded.data());
        assertEquals("t1", decoded.transferId());

        WireMapping.Encoded ended = WireMapping.encode(new Messages.SessionEnded("SLOW_CONSUMER"), "bob");
        assertEquals("{\"type\":\"SESSION_ENDED\",\"body\":{\"reason\":\"SLOW_CONSUMER\"}}",
                new String(MessageCodec.encodeMessage(((WireMapping.Shared) ended).message()), StandardCharsets.UTF_8));
        WireMapping.BindFields bind = WireMapping.decodeBind(Map.of("session_id", "s", "nonce", "n", "proof", "p"));
        assertEquals("s", bind.sessionId());
        assertTrue(WireMapping.fromExtension("LOGOUT", Map.of()) instanceof Messages.Logout);
        assertThrows(IllegalArgumentException.class, () -> WireMapping.fromShared(new AppMessage(
                AppMessage.MessageType.CHAT_DELIVER, null,
                new MessageSchemas.ChatDeliverBody("m", "x", "t", 1))), "server-only type from client");
    }

    @Test
    void configDefaultsValidationAndRedaction() {
        ServerConfig d = ServerConfig.defaults();
        assertEquals(9000, d.tcpPort());
        assertEquals(9001, d.udpPort());
        assertEquals(2000, d.longValue("heartbeat_interval_ms"));
        assertEquals(10000, d.longValue("session_timeout_ms"));

        Properties typo = new Properties();
        typo.setProperty("server_tcp_prot", "1");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(typo));
        assertThrows(IllegalArgumentException.class, () -> d.with("server_tcp_port", 70000));
        assertThrows(IllegalArgumentException.class, () -> d.with("session_timeout_ms", 1000));
        assertEquals("******", d.with("tls_keystore_password", "secret").redacted().get("tls_keystore_password"));

        // Report item 06: file/payload limits follow the shared protocol limits.
        assertEquals(ProtocolLimits.MAX_FILE_CHUNK_SIZE, d.intValue("file_max_chunk_bytes"));
        assertEquals(ProtocolLimits.MAX_FILE_SIZE_BYTES, d.longValue("file_max_size_bytes"));
        assertThrows(IllegalArgumentException.class,
                () -> d.with("file_max_chunk_bytes", ProtocolLimits.MAX_FILE_CHUNK_SIZE + 1));
        assertThrows(IllegalArgumentException.class,
                () -> d.with("file_max_size_bytes", ProtocolLimits.MAX_FILE_SIZE_BYTES + 1));
        assertThrows(IllegalArgumentException.class,
                () -> d.with("max_udp_payload_bytes", ProtocolLimits.MAX_UDP_PAYLOAD_BYTES + 1));
        assertThrows(IllegalArgumentException.class,
                () -> d.with("file_max_active_per_user", ProtocolLimits.MAX_ACTIVE_TRANSFERS + 1));
        assertEquals(8, d.fileLimits().windowChunks(ProtocolLimits.MAX_FILE_CHUNK_SIZE));
        assertTrue(d.intValue("outbound_window_per_session") + d.intValue("file_relay_window_max_chunks")
                <= 32, "chat window + one transfer window fit the transport's 32 pending messages per peer");
    }
}
