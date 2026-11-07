package org.streamcollab.server.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.streamcollab.server.routing.Messages;
import org.streamcollab.server.routing.Messages.ChatStatus;
import org.streamcollab.server.routing.Messages.Target;
import org.streamcollab.server.routing.Messages.TargetKind;
import org.streamcollab.server.sessions.ErrorCode;

/**
 * Maps between server message records and the agreed JSON application messages
 * {@code {type, request_id?, body}} with snake_case fields (docs/server.md "UDP application
 * messages"). The transport adapter uses it together with the shared codec:
 *
 * <ul>
 *   <li>For JSON messages the adapter passes the parsed {@code body} object.</li>
 *   <li>For FILE_CHUNK the binary envelope is the shared protocol's; the adapter passes the parsed
 *       header fields ({@code transfer_id, chunk_index, offset}) as {@code body} and the raw bytes
 *       as {@code binary} (never Base64 on UDP).</li>
 * </ul>
 * All decoders are strict: unknown fields, wrong types or missing fields throw
 * {@link IllegalArgumentException} (map to PROTOCOL_ERROR).
 */
public final class WireMapping {
    private WireMapping() {
    }

    /** Encoded outbound message; {@code binary} is non-null only for FILE_CHUNK. */
    public record Encoded(String type, Map<String, Object> body, byte[] binary) {
    }

    /** Parsed UDP_BIND {session_id, nonce, proof}. */
    public record BindFields(String sessionId, String nonce, String proof) {
    }

    public static boolean isBind(String type) {
        return "UDP_BIND".equals(type);
    }

    public static BindFields decodeBind(Map<String, Object> body) {
        Json.Obj b = new Json.Obj(body).only("session_id", "nonce", "proof");
        return new BindFields(b.str("session_id"), b.str("nonce"), b.str("proof"));
    }

    // ---------------------------------------------------------------- inbound

    public static Messages.Inbound decodeInbound(String type, Map<String, Object> body, byte[] binary) {
        Json.Obj b = new Json.Obj(body);
        if (binary != null && !"FILE_CHUNK".equals(type)) {
            throw new IllegalArgumentException("binary payload only allowed for FILE_CHUNK");
        }
        return switch (type) {
            case "CHAT_SEND" -> {
                b.only("message_id", "target", "text");
                yield new Messages.ChatSend(b.str("message_id"), target(b.obj("target")), b.str("text"));
            }
            case "CHAT_RECEIPT" -> {
                b.only("message_id", "recipient_id", "status");
                yield new Messages.ChatReceipt(b.str("message_id"), b.optStr("recipient_id"),
                        enumValue(ChatStatus.class, b.str("status")), null);
            }
            case "HEARTBEAT" -> {
                b.only("timestamp");
                yield new Messages.Heartbeat(b.lng("timestamp"));
            }
            case "LOGOUT" -> {
                b.only();
                yield new Messages.Logout();
            }
            case "FILE_OFFER" -> {
                b.only("transfer_id", "recipient_id", "filename", "size_bytes", "chunk_size", "sha256");
                yield new Messages.FileOffer(b.str("transfer_id"), b.str("recipient_id"), b.str("filename"),
                        b.lng("size_bytes"), b.integer("chunk_size"), b.str("sha256"));
            }
            case "FILE_ACCEPT" -> {
                b.only("transfer_id");
                yield new Messages.FileAccept(b.str("transfer_id"));
            }
            case "FILE_REJECT" -> {
                b.only("transfer_id", "reason");
                yield new Messages.FileReject(b.str("transfer_id"), b.optStr("reason"));
            }
            case "FILE_CHUNK" -> {
                b.only("transfer_id", "chunk_index", "offset");
                if (binary == null) {
                    throw new IllegalArgumentException("FILE_CHUNK requires binary data");
                }
                yield new Messages.FileChunk(b.str("transfer_id"), b.lng("chunk_index"), b.lng("offset"), binary);
            }
            case "FILE_FINISH" -> {
                b.only("transfer_id");
                yield new Messages.FileFinish(b.str("transfer_id"));
            }
            case "FILE_COMPLETE" -> {
                b.only("transfer_id", "verified_sha256");
                yield new Messages.FileComplete(b.str("transfer_id"), b.str("verified_sha256"));
            }
            case "FILE_CANCEL" -> {
                b.only("transfer_id", "reason");
                yield new Messages.FileCancel(b.str("transfer_id"), b.optStr("reason"));
            }
            default -> throw new IllegalArgumentException("unknown or server-only message type: " + type);
        };
    }

    private static Target target(Json.Obj t) {
        t.only("kind", "user_id");
        TargetKind kind = enumValue(TargetKind.class, t.str("kind"));
        return kind == TargetKind.GLOBAL ? Target.global() : Target.direct(t.str("user_id"));
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String name) {
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid " + type.getSimpleName() + ": " + name);
        }
    }

    // ---------------------------------------------------------------- outbound

    public static Encoded encodeOutbound(Messages.Outbound m) {
        return switch (m) {
            case Messages.ChatDeliver d -> json("CHAT_DELIVER", Json.obj(
                    "message_id", d.messageId(), "sender_id", d.senderId(), "target", target(d.target()),
                    "text", d.text(), "server_time", d.serverTime().toString()));
            case Messages.ChatReceipt r -> {
                Map<String, Object> body = Json.obj("message_id", r.messageId(), "status", r.status().name());
                if (r.recipientId() != null) {
                    body.put("recipient_id", r.recipientId());
                }
                if (r.error() != null) {
                    body.put("error", error(r.error(), r.error().name(), r.error().retryableByDefault()));
                }
                yield json("CHAT_RECEIPT", body);
            }
            case Messages.PresenceUpdate p -> {
                List<Object> users = new ArrayList<>();
                for (Messages.UserEntry u : p.users()) {
                    users.add(Json.obj("user_id", u.userId(), "display_name", u.displayName(), "status", u.status()));
                }
                yield json("PRESENCE_UPDATE", Json.obj("revision", p.revision(), "users", users));
            }
            case Messages.HeartbeatAck h -> json("HEARTBEAT", Json.obj("timestamp", h.timestamp(),
                    "server_time", h.serverTime().toString()));
            case Messages.BindOk b -> json("UDP_BIND_OK", Json.obj("session_id", b.sessionId(), "user_id", b.userId()));
            case Messages.SessionEnded s -> json("SESSION_ENDED", Json.obj("reason", s.reason()));
            case Messages.ErrorNotice e -> {
                Map<String, Object> body = error(e.code(), e.message(), e.retryable());
                if (e.refId() != null) {
                    body.put("ref_id", e.refId());
                }
                yield json("ERROR", body);
            }
            case Messages.FileOfferNotice o -> json("FILE_OFFER", Json.obj("transfer_id", o.transferId(),
                    "sender_id", o.senderId(), "filename", o.filename(), "size_bytes", o.sizeBytes(),
                    "chunk_size", (long) o.chunkSize(), "sha256", o.sha256()));
            case Messages.FileAccept a -> json("FILE_ACCEPT", Json.obj("transfer_id", a.transferId()));
            case Messages.FileReject r -> json("FILE_REJECT", Json.obj("transfer_id", r.transferId(),
                    "reason", r.reason()));
            case Messages.FileChunk c -> new Encoded("FILE_CHUNK", Json.obj("transfer_id", c.transferId(),
                    "chunk_index", c.chunkIndex(), "offset", c.offset()), c.data());
            case Messages.FileFinish f -> json("FILE_FINISH", Json.obj("transfer_id", f.transferId()));
            case Messages.FileComplete c -> json("FILE_COMPLETE", Json.obj("transfer_id", c.transferId(),
                    "verified_sha256", c.verifiedSha256()));
            case Messages.FileCancel c -> json("FILE_CANCEL", Json.obj("transfer_id", c.transferId(),
                    "reason", c.reason()));
        };
    }

    private static Map<String, Object> target(Target t) {
        return t.kind() == TargetKind.GLOBAL ? Json.obj("kind", "GLOBAL")
                : Json.obj("kind", "DIRECT", "user_id", t.userId());
    }

    private static Map<String, Object> error(ErrorCode code, String message, boolean retryable) {
        return Json.obj("code", code.name(), "message", message, "retryable", retryable);
    }

    private static Encoded json(String type, Map<String, Object> body) {
        return new Encoded(type, body, null);
    }
}
