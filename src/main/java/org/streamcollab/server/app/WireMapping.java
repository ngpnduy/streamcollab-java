package org.streamcollab.server.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.ChatStatus;
import org.streamcollab.server.routing.Messages.Target;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.AppMessage.MessageType;
import org.streamcollab.shared.models.MessageSchemas;
import org.streamcollab.shared.models.MessageSchemas.ChatDeliverBody;
import org.streamcollab.shared.models.MessageSchemas.ChatReceiptBody;
import org.streamcollab.shared.models.MessageSchemas.ChatSendBody;
import org.streamcollab.shared.models.MessageSchemas.FileAcceptBody;
import org.streamcollab.shared.models.MessageSchemas.FileCancelBody;
import org.streamcollab.shared.models.MessageSchemas.FileChunkBody;
import org.streamcollab.shared.models.MessageSchemas.FileCompleteBody;
import org.streamcollab.shared.models.MessageSchemas.FileFinishBody;
import org.streamcollab.shared.models.MessageSchemas.FileOfferBody;
import org.streamcollab.shared.models.MessageSchemas.FileRejectBody;
import org.streamcollab.shared.models.MessageSchemas.HeartbeatBody;
import org.streamcollab.shared.models.MessageSchemas.PresenceUpdateBody;
import org.streamcollab.shared.models.MessageSchemas.ReceiptStatus;
import org.streamcollab.shared.models.MessageSchemas.UserSummary;
import org.streamcollab.shared.protocol.FileChunkCodec;

/**
 * Maps between the server's message records and the shared wire model (decision D13: the server
 * uses Member 1's {@code AppMessage}/{@code MessageCodec}/{@code FileChunkCodec}, not its own codec).
 *
 * <p>The transport adapter uses it like this:
 * <pre>
 * inbound JSON  : MessageCodec.decodeMessage(payload) -> WireMapping.fromShared(appMessage)
 * inbound FILE  : WireMapping.fromChunk(payload)                     (FileChunkCodec)
 * outbound      : switch (WireMapping.encode(message)) {
 *                   case Shared s    -> MessageCodec.encodeMessage(s.message())
 *                   case Chunk c     -> c.payload()                    (already FileChunkCodec bytes)
 *                   case Extension e -> server-only type, see below }
 * </pre>
 *
 * <h2>Server-only types (not yet in the shared {@code MessageType} enum)</h2>
 * {@code UDP_BIND}, {@code UDP_BIND_OK}, {@code LOGOUT}, {@code SESSION_ENDED} and {@code ERROR} are
 * returned as {@link Extension} ({@code {type, body}} JSON via {@link Json}) and decoded by
 * {@link #decodeBind} / {@link #fromExtension}. They should be added to the shared enum (Member 1).
 *
 * <h2>Known schema gaps (shared schema has no field for them yet)</h2>
 * <ul>
 *   <li>Forwarded {@code FILE_OFFER} cannot carry {@code sender_id}; top-level {@code recipient_id} is
 *       the addressed recipient. Proposal: optional {@code sender_id} in {@code FileOfferBody}.</li>
 *   <li>{@code CHAT_RECEIPT FAILED} cannot carry the error code. Proposal: optional {@code error}.</li>
 * </ul>
 * All decoders reject malformed input with {@link IllegalArgumentException} (map to PROTOCOL_ERROR).
 */
public final class WireMapping {
    private WireMapping() {
    }

    /** Result of encoding an outbound server message. */
    public sealed interface Encoded permits Shared, Chunk, Extension {
    }

    /** Encode with {@code MessageCodec.encodeMessage}. */
    public record Shared(AppMessage message) implements Encoded {
    }

    /** Binary FILE_CHUNK envelope already encoded with {@link FileChunkCodec}. */
    public record Chunk(byte[] payload) implements Encoded {
    }

    /** Server-only message type (see class comment). */
    public record Extension(String type, Map<String, Object> body) implements Encoded {
        public String toJson() {
            return Json.write(Json.obj("type", type, "body", body));
        }
    }

    /** Parsed UDP_BIND {session_id, nonce, proof}. */
    public record BindFields(String sessionId, String nonce, String proof) {
    }

    // ---------------------------------------------------------------- inbound

    /** Client message decoded by {@code MessageCodec} -> server record. */
    public static Messages.Inbound fromShared(AppMessage m) {
        if (m == null || m.type() == null) {
            throw new IllegalArgumentException("missing message");
        }
        return switch (m.body()) {
            case ChatSendBody b -> new Messages.ChatSend(b.messageId(), target(b.target()), b.text());
            case ChatReceiptBody b -> new Messages.ChatReceipt(b.messageId(), b.recipientId(),
                    ChatStatus.valueOf(b.status().name()), null);
            case HeartbeatBody b -> new Messages.Heartbeat(b.timestamp());
            case FileOfferBody b -> new Messages.FileOffer(b.transferId(), required(m.recipientId(), "recipient_id"),
                    b.filename(), b.sizeBytes(), b.chunkSize(), b.sha256());
            case FileAcceptBody b -> new Messages.FileAccept(b.transferId());
            case FileRejectBody b -> new Messages.FileReject(b.transferId(), b.reason());
            case FileFinishBody b -> new Messages.FileFinish(b.transferId());
            case FileCompleteBody b -> new Messages.FileComplete(b.transferId(), b.verifiedSha256());
            case FileCancelBody b -> new Messages.FileCancel(b.transferId(), b.reason());
            default -> throw new IllegalArgumentException("server-only message type from client: " + m.type());
        };
    }

    /** Binary FILE_CHUNK payload from a FILE stream -> server record. */
    public static Messages.FileChunk fromChunk(byte[] payload) {
        FileChunkCodec.Chunk c = FileChunkCodec.decode(payload);
        return new Messages.FileChunk(c.metadata().transferId(), c.metadata().chunkIndex(), c.metadata().offset(),
                c.data());
    }

    public static boolean isBind(String type) {
        return "UDP_BIND".equals(type);
    }

    public static BindFields decodeBind(Map<String, Object> body) {
        Json.Obj b = new Json.Obj(body).only("session_id", "nonce", "proof");
        return new BindFields(b.str("session_id"), b.str("nonce"), b.str("proof"));
    }

    /** Server-only client messages other than UDP_BIND. */
    public static Messages.Inbound fromExtension(String type, Map<String, Object> body) {
        if ("LOGOUT".equals(type)) {
            new Json.Obj(body).only();
            return new Messages.Logout();
        }
        throw new IllegalArgumentException("unknown message type: " + type);
    }

    private static Target target(MessageSchemas.Target t) {
        if (t == null || t.kind() == null) {
            throw new IllegalArgumentException("missing target");
        }
        return t.kind() == MessageSchemas.TargetKind.GLOBAL ? Target.global() : Target.direct(t.userId());
    }

    private static String required(String v, String name) {
        if (v == null) {
            throw new IllegalArgumentException("missing " + name);
        }
        return v;
    }

    // ---------------------------------------------------------------- outbound

    /**
     * @param recipientUserId user ID of the session the message is sent to (used as the FILE_OFFER
     *                        routing envelope)
     */
    public static Encoded encode(Messages.Outbound m, String recipientUserId) {
        return switch (m) {
            case Messages.ChatDeliver d -> shared(MessageType.CHAT_DELIVER, new ChatDeliverBody(d.messageId(),
                    d.senderId(), d.text(), d.serverTime().toEpochMilli(),
                    new MessageSchemas.Target(MessageSchemas.TargetKind.valueOf(d.target().kind().name()),
                            d.target().userId())));
            case Messages.ChatReceipt r -> shared(MessageType.CHAT_RECEIPT, new ChatReceiptBody(r.messageId(),
                    r.recipientId(), ReceiptStatus.valueOf(r.status().name())));
            case Messages.PresenceUpdate p -> {
                List<UserSummary> users = new ArrayList<>();
                for (Messages.UserEntry u : p.users()) {
                    users.add(new UserSummary(u.userId(), u.displayName(), u.status()));
                }
                yield shared(MessageType.PRESENCE_UPDATE, new PresenceUpdateBody(p.revision(), users));
            }
            case Messages.HeartbeatAck h -> shared(MessageType.HEARTBEAT, new HeartbeatBody(h.timestamp()));
            case Messages.FileOfferNotice o -> new Shared(new AppMessage(MessageType.FILE_OFFER, null,
                    new FileOfferBody(o.transferId(), o.filename(), o.sizeBytes(), o.chunkSize(), o.sha256()),
                    recipientUserId));
            case Messages.FileAccept a -> shared(MessageType.FILE_ACCEPT, new FileAcceptBody(a.transferId()));
            case Messages.FileReject r -> shared(MessageType.FILE_REJECT, new FileRejectBody(r.transferId(),
                    reason(r.reason())));
            case Messages.FileChunk c -> new Chunk(FileChunkCodec.encode(
                    new FileChunkBody(c.transferId(), c.chunkIndex(), c.offset()), c.data()));
            case Messages.FileFinish f -> shared(MessageType.FILE_FINISH, new FileFinishBody(f.transferId()));
            case Messages.FileComplete c -> shared(MessageType.FILE_COMPLETE, new FileCompleteBody(c.transferId(),
                    c.verifiedSha256()));
            case Messages.FileCancel c -> shared(MessageType.FILE_CANCEL, new FileCancelBody(c.transferId(),
                    reason(c.reason())));
            case Messages.BindOk b -> new Extension("UDP_BIND_OK", Json.obj("session_id", b.sessionId(),
                    "user_id", b.userId()));
            case Messages.SessionEnded s -> new Extension("SESSION_ENDED", Json.obj("reason", s.reason()));
            case Messages.ErrorNotice e -> {
                Map<String, Object> body = Json.obj("code", e.code().name(), "message", e.message(),
                        "retryable", e.retryable());
                if (e.refId() != null) {
                    body.put("ref_id", e.refId());
                }
                yield new Extension("ERROR", body);
            }
        };
    }

    private static Shared shared(MessageType type, AppMessage.MessageBody body) {
        return new Shared(new AppMessage(type, null, body));
    }

    private static String reason(String r) {
        return r == null || r.isBlank() ? "UNSPECIFIED" : r;
    }
}
