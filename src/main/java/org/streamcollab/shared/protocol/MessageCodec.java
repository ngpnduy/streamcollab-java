package org.streamcollab.shared.protocol;

import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.AppMessage.*;
import org.streamcollab.shared.models.MessageSchemas.*;

public final class MessageCodec {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .withCoercionConfig(LogicalType.Textual, config -> {
            for (var shape : java.util.List.of(
                    CoercionInputShape.Boolean,
                    CoercionInputShape.Integer,
                    CoercionInputShape.Float))
                config.setCoercion(shape, CoercionAction.Fail);
        }).build();
    private static final Set<String> FIELDS = Set.of("type", "request_id", "body", "recipient_id");

    private static Class<? extends MessageBody> schema(MessageType type) {
        return switch (type) {
            case UDP_BIND -> BindBody.class;
            case UDP_BIND_OK -> BindOkBody.class;
            case LOGOUT -> LogoutBody.class;
            case SESSION_ENDED -> SessionEndedBody.class;
            case ERROR -> ErrorBody.class;
            case CHAT_SEND -> ChatSendBody.class;
            case CHAT_DELIVER -> ChatDeliverBody.class;
            case CHAT_RECEIPT -> ChatReceiptBody.class;
            case PRESENCE_UPDATE -> PresenceUpdateBody.class;
            case HEARTBEAT -> HeartbeatBody.class;
            case FILE_OFFER -> FileOfferBody.class;
            case FILE_ACCEPT -> FileAcceptBody.class;
            case FILE_REJECT -> FileRejectBody.class;
            case FILE_FINISH -> FileFinishBody.class;
            case FILE_COMPLETE -> FileCompleteBody.class;
            case FILE_CANCEL -> FileCancelBody.class;
            case FILE_CHUNK -> throw invalid("Use the binary file envelope");
        };
    }

    public static byte[] encodeMessage(AppMessage message) {
        require(message != null && message.type() != null && schema(message.type()).isInstance(message.body()));
        if (message.requestId() != null) id(message.requestId());
        routing(message.type(), message.recipientId());
        validate(message.body());
        var root = MAPPER.createObjectNode().put("type", message.type().name());
        if (message.requestId() != null) root.put("request_id", message.requestId());
        if (message.recipientId() != null) root.put("recipient_id", message.recipientId());
        root.set("body", MAPPER.valueToTree(message.body()));
        try {
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            require(bytes.length <= ProtocolLimits.MAX_APP_MESSAGE_BYTES);
            return bytes;
        } catch (IOException ex) { throw invalid("Cannot encode application envelope"); }
    }

    public static AppMessage decodeMessage(byte[] bytes) {
        require(bytes != null && bytes.length > 0 && bytes.length <= ProtocolLimits.MAX_APP_MESSAGE_BYTES);
        try {
            var root = MAPPER.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            require(root != null && root.isObject() && root.path("type").isTextual() && root.path("body").isObject());
            root.fieldNames().forEachRemaining(name -> require(FIELDS.contains(name)));
            var type = MessageType.valueOf(root.get("type").textValue());
            String request = null;
            if (root.has("request_id")) {
                request = root.get("request_id").textValue();
                id(request);
            }
            var body = root.get("body");
            var value = MAPPER.treeToValue(body, schema(type));
            validate(value);
            String recipient = root.path("recipient_id").textValue();
            require(!root.has("recipient_id") || recipient != null);
            routing(type, recipient);
            return new AppMessage(type, request, value, recipient);
        } catch (IOException | IllegalArgumentException ex) {
            throw invalid("Invalid application envelope");
        }
    }

    private static void validate(MessageBody body) {
        switch (body) {
            case BindBody b -> { id(b.sessionId()); id(b.nonce()); id(b.proof()); }
            case BindOkBody b -> { id(b.sessionId()); id(b.userId()); }
            case LogoutBody ignored -> {}
            case SessionEndedBody b -> text(b.reason());
            case ErrorBody b -> { id(b.code()); text(b.message()); if (b.refId() != null) id(b.refId()); }
            case ChatSendBody b -> {
                id(b.messageId()); text(b.text()); require(b.target() != null && b.target().kind() != null);
                if (b.target().kind() == TargetKind.DIRECT) id(b.target().userId());
                else require(b.target().userId() == null);
            }
            case ChatDeliverBody b -> {
                id(b.messageId()); id(b.senderId()); text(b.text()); require(b.serverTime() >= 0);
                require(b.text().getBytes(StandardCharsets.UTF_8).length <= 4096);
                require(b.target() != null && b.target().kind() != null);
                if (b.target().kind() == TargetKind.DIRECT) id(b.target().userId());
                else require(b.target().userId() == null);
            }
            case ChatReceiptBody b -> {
                id(b.messageId()); require(b.status() != null);
                if (b.error() != null) { require(b.status() == ReceiptStatus.FAILED); id(b.error().code()); }
                if (b.recipientId() != null || b.status() == ReceiptStatus.DELIVERED_TO_RECIPIENT) id(b.recipientId());
            }
            case HeartbeatBody b -> require(b.timestamp() >= 0);
            case PresenceUpdateBody b -> {
                require(b.revision() >= 0 && b.users() != null && b.users().size() <= 1024);
                var seen = new java.util.HashSet<String>();
                for (var user : b.users()) {
                    require(user != null); id(user.userId()); text(user.displayName()); text(user.status());
                    require(seen.add(user.userId()));
                }
            }
            case FileOfferBody b -> {
                id(b.transferId()); text(b.filename());
                if (b.senderId() != null) id(b.senderId());
                require(b.filename().length() <= ProtocolLimits.MAX_FILENAME_LENGTH && b.sizeBytes() >= 0
                    && b.sizeBytes() <= ProtocolLimits.MAX_FILE_SIZE_BYTES && b.chunkSize() > 0
                    && b.chunkSize() <= ProtocolLimits.MAX_FILE_CHUNK_SIZE); hash(b.sha256());
            }
            case FileFinishBody b -> id(b.transferId());
            case FileCompleteBody b -> { id(b.transferId()); hash(b.verifiedSha256()); }
            case FileAcceptBody b -> id(b.transferId());
            case FileCancelBody b -> { id(b.transferId()); text(b.reason()); }
            case FileRejectBody b -> { id(b.transferId()); text(b.reason()); }
            default -> throw invalid("Unsupported body");
        }
    }

    private static void routing(MessageType type, String recipient) {
        if (type == MessageType.FILE_OFFER) id(recipient);
        else require(recipient == null);
    }

    private static void hash(String value) { require(value != null && value.matches("[a-fA-F0-9]{64}")); }
    private static void text(String value) { require(value != null && !value.isBlank()); }
    private static void id(String value) { text(value); require(value.getBytes(StandardCharsets.UTF_8).length <= 128); }
    private static void require(boolean ok) { if (!ok) throw invalid("Invalid application message field"); }
    private static ProtocolException invalid(String reason) {
        return new ProtocolException(ProtocolException.ErrorCode.PROTOCOL_ERROR, reason, false);
    }
}
