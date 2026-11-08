package org.streamcollab.unit.protocol;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.streamcollab.shared.models.*;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.*;
import static org.streamcollab.shared.models.AppMessage.MessageType.*;

public final class ApplicationWireCheck {
    public static void main(String[] args) throws Exception {
        String hash = "ab".repeat(32);
        var messages = List.of(
            new AppMessage(CHAT_SEND, "r", new ChatSendBody("m", new Target(TargetKind.DIRECT, "b"), "Xin chào")),
            new AppMessage(CHAT_DELIVER, null, new ChatDeliverBody("m", "a", "hello", 12, new Target(TargetKind.DIRECT, "b"))),
            new AppMessage(CHAT_RECEIPT, null, new ChatReceiptBody("m", null, ReceiptStatus.ACCEPTED_BY_SERVER)),
            new AppMessage(PRESENCE_UPDATE, null, new PresenceUpdateBody(1, List.of(new UserSummary("a","A","online")))),
            new AppMessage(HEARTBEAT, null, new HeartbeatBody(0)),
            new AppMessage(FILE_OFFER, "r", new FileOfferBody("t","a.bin",0,512,hash), "b"),
            new AppMessage(FILE_ACCEPT, null, new FileAcceptBody("t")),
            new AppMessage(FILE_REJECT, null, new FileRejectBody("t","busy")),
            new AppMessage(FILE_CANCEL, null, new FileCancelBody("t","cancelled")),
            new AppMessage(FILE_FINISH, null, new FileFinishBody("t")),
            new AppMessage(FILE_COMPLETE, null, new FileCompleteBody("t", hash))
        );
        var stream = new ByteArrayOutputStream();
        for (var m : messages) TcpFrames.write(stream, MessageCodec.encodeMessage(m));
        var input = new ByteArrayInputStream(stream.toByteArray());
        for (var m : messages) check(m.equals(MessageCodec.decodeMessage(TcpFrames.read(input))));
        check(input.available() == 0);

        for (String json : List.of(
                "{\"type\":\"HEARTBEAT\",\"body\":{}}",
                "{\"type\":\"CHAT_DELIVER\",\"body\":{\"message_id\":\"m\",\"sender_id\":\"a\",\"text\":\"legacy without routing\",\"server_time\":1}}",
                "{\"type\":\"HEARTBEAT\",\"body\":{\"timestamp\":-1}}",
                "{\"type\":\"HEARTBEAT\",\"body\":{\"timestamp\":1},\"type\":\"HEARTBEAT\"}",
                "{\"type\":\"FILE_ACCEPT\",\"body\":{\"transfer_id\":9}}",
                "{\"type\":\"FILE_ACCEPT\",\"body\":{\"transfer_id\":\"a\",\"extra\":0}}")) {
            try {
                MessageCodec.decodeMessage(json.getBytes(StandardCharsets.UTF_8));
                throw new AssertionError("Expected rejection: " + json);
            } catch (ProtocolException expected) { check(expected.getCode() == ProtocolException.ErrorCode.PROTOCOL_ERROR); }
        }
        for (byte[] bytes : List.of(new byte[]{0,2,0,0}, new byte[]{0,0,0,2,1})) {
            try {
                TcpFrames.read(new ByteArrayInputStream(bytes));
                throw new AssertionError("Expected invalid or truncated TLS frame");
            } catch (IOException expected) { }
        }
        var metadata = new FileChunkBody("t", 0, 0);
        byte[] data = new byte[ProtocolLimits.MAX_FILE_CHUNK_SIZE];
        new Random(7).nextBytes(data);
        var chunk = FileChunkCodec.decode(FileChunkCodec.encode(metadata, data));
        check(chunk.metadata().equals(metadata) && Arrays.equals(chunk.data(), data));
        try {
            FileChunkCodec.decode(new byte[21]);
            throw new AssertionError("Expected invalid binary envelope");
        } catch (IllegalArgumentException expected) { }
        System.out.println("PASS: application schemas, TLS framing and binary file chunks");
    }

    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
