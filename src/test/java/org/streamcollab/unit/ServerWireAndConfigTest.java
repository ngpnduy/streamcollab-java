package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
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

    @Test
    void wireMappingDecodesStrictlyAndEncodesSnakeCase() throws Exception {
        Messages.Inbound in = WireMapping.decodeInbound("CHAT_SEND", Json.parseObject(
                "{\"message_id\":\"m1\",\"target\":{\"kind\":\"DIRECT\",\"user_id\":\"bob\"},\"text\":\"hi\"}"),
                null);
        ChatSend cs = (ChatSend) in;
        assertEquals(TargetKind.DIRECT, cs.target().kind());
        assertEquals("bob", cs.target().userId());
        assertThrows(IllegalArgumentException.class, () -> WireMapping.decodeInbound("CHAT_SEND",
                Json.parseObject("{\"message_id\":\"m1\",\"target\":{\"kind\":\"GLOBAL\"},\"text\":\"x\","
                        + "\"sender_id\":\"admin\"}"), null), "sender_id cannot be supplied by clients");
        assertThrows(IllegalArgumentException.class,
                () -> WireMapping.decodeInbound("CHAT_DELIVER", Map.of(), null), "server-only type");

        byte[] data = {1, 2, 3};
        Messages.FileChunk chunk = (Messages.FileChunk) WireMapping.decodeInbound("FILE_CHUNK",
                Json.parseObject("{\"transfer_id\":\"t\",\"chunk_index\":0,\"offset\":0}"), data);
        WireMapping.Encoded enc = WireMapping.encodeOutbound(chunk);
        assertArrayEquals(data, enc.binary());
        assertEquals("FILE_CHUNK", enc.type());

        WireMapping.Encoded receipt = WireMapping.encodeOutbound(new Messages.ChatReceipt("m1", "bob",
                Messages.ChatStatus.FAILED, ErrorCode.PEER_OFFLINE));
        String json = Json.write(receipt.body());
        assertTrue(json.contains("\"recipient_id\":\"bob\""));
        assertTrue(json.contains("\"code\":\"PEER_OFFLINE\""));
        assertTrue(json.contains("\"retryable\":true"));

        WireMapping.Encoded deliver = WireMapping.encodeOutbound(new Messages.ChatDeliver("m1", "alice",
                Messages.Target.global(), "hi", Instant.parse("2026-11-06T00:00:00Z")));
        assertEquals("{\"message_id\":\"m1\",\"sender_id\":\"alice\",\"target\":{\"kind\":\"GLOBAL\"},"
                + "\"text\":\"hi\",\"server_time\":\"2026-11-06T00:00:00Z\"}", Json.write(deliver.body()));

        WireMapping.BindFields bind = WireMapping.decodeBind(Json.parseObject(
                "{\"session_id\":\"s\",\"nonce\":\"n\",\"proof\":\"p\"}"));
        assertEquals("s", bind.sessionId());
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
    }
}
