package org.streamcollab.server.routing;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.streamcollab.server.sessions.ErrorCode;

/**
 * Typed application messages handled by the server (task_assignment.md 5.5 and 5.6).
 *
 * <p>These records are the server's view of the wire messages after decoding. The JSON mapping
 * ({@code {type, request_id?, body}} with snake_case fields) lives in
 * {@code org.streamcollab.server.app.WireMapping}; the binary FILE_CHUNK envelope belongs to the
 * shared protocol (Member 1). Records that implement both {@link Inbound} and {@link Outbound}
 * are relayed unchanged.
 *
 * <p>Buffer ownership: {@link FileChunk#data()} is never mutated by the server; the same array
 * is forwarded to the recipient's transport, which must not mutate it either.
 */
public final class Messages {
    private Messages() {
    }

    /**
     * Opaque client-chosen ID (message_id, transfer_id): 1-64 of {@code [A-Za-z0-9_.-]}, e.g.
     * {@code msg-<uuid>}. Uniqueness is required only per sending client; the server namespaces IDs
     * where they cross users (see {@link #deliveryId}). {@code ':'} is reserved for that namespace.
     */
    public static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    /** SHA-256 as hex; accepted in either case (shared codec rule) and compared in lower case. */
    public static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    public static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /**
     * Server-assigned ID under which a chat message is delivered to recipients:
     * {@code <sender_user_id>:<client message_id>}. User IDs contain no {@code ':'}, so the pair is
     * unambiguous and two senders that pick the same local ID never collide. Recipients echo this
     * ID in their CHAT_RECEIPT; the sender always sees its own original message_id.
     */
    public static String deliveryId(String senderUserId, String messageId) {
        return senderUserId + ":" + messageId;
    }

    /** Client to server. */
    public sealed interface Inbound permits ChatSend, ChatReceipt, Heartbeat, Logout, FileOffer, FileAccept,
            FileReject, FileChunk, FileFinish, FileComplete, FileCancel {
    }

    /** Server to client. */
    public sealed interface Outbound permits ChatDeliver, ChatReceipt, PresenceUpdate, HeartbeatAck, BindOk,
            SessionEnded, ErrorNotice, FileOfferNotice, FileAccept, FileReject, FileChunk, FileFinish, FileComplete,
            FileCancel {
    }

    // ---------------------------------------------------------------- chat

    public enum TargetKind {
        GLOBAL, DIRECT
    }

    /** {@code {kind: GLOBAL} | {kind: DIRECT, user_id}}. */
    public record Target(TargetKind kind, String userId) {
        public Target {
            Objects.requireNonNull(kind, "kind");
            if (kind == TargetKind.GLOBAL && userId != null) {
                throw new IllegalArgumentException("GLOBAL target has no user_id");
            }
            if (kind == TargetKind.DIRECT && userId == null) {
                throw new IllegalArgumentException("DIRECT target requires user_id");
            }
        }

        public static Target global() {
            return new Target(TargetKind.GLOBAL, null);
        }

        public static Target direct(String userId) {
            return new Target(TargetKind.DIRECT, userId);
        }
    }

    public enum ChatStatus {
        ACCEPTED_BY_SERVER, DELIVERED_TO_RECIPIENT, FAILED
    }

    /** CHAT_SEND {message_id, target, text}. Sender identity comes from the session. */
    public record ChatSend(String messageId, Target target, String text) implements Inbound {
    }

    /**
     * CHAT_DELIVER {message_id, sender_id, target, text, server_time}. {@code target} is the
     * original target as seen by the recipient (GLOBAL, or DIRECT addressed to the recipient) so
     * the UI can place the message in the right conversation.
     */
    public record ChatDeliver(String messageId, String senderId, Target target, String text, Instant serverTime)
            implements Outbound {
    }

    /**
     * CHAT_RECEIPT {message_id, recipient_id?, status, error?}.
     * Inbound: a recipient agent acknowledges DELIVERED_TO_RECIPIENT (recipient_id ignored, taken
     * from the session). Outbound: server acceptance, forwarded delivery, or failure with a code.
     */
    public record ChatReceipt(String messageId, String recipientId, ChatStatus status, ErrorCode error)
            implements Inbound, Outbound {
    }

    // ---------------------------------------------------------------- session / presence

    /** HEARTBEAT {timestamp} from the client (client clock, echoed back). */
    public record Heartbeat(long timestamp) implements Inbound {
    }

    /** HEARTBEAT reply {timestamp (echo), server_time}. */
    public record HeartbeatAck(long timestamp, Instant serverTime) implements Outbound {
    }

    /** LOGOUT {} over authenticated UDP. */
    public record Logout() implements Inbound {
    }

    /** UDP_BIND_OK {session_id, user_id}. */
    public record BindOk(String sessionId, String userId) implements Outbound {
    }

    /** SESSION_ENDED {reason}; best effort, the client may already be gone. */
    public record SessionEnded(String reason) implements Outbound {
    }

    public record UserEntry(String userId, String displayName, String status) {
    }

    /** PRESENCE_UPDATE {revision, users}: full snapshot, revision increases per server instance. */
    public record PresenceUpdate(long revision, List<UserEntry> users) implements Outbound {
        public PresenceUpdate {
            users = List.copyOf(users);
        }
    }

    /** ERROR {code, message, retryable, ref_id?}: request-level failure not covered by a receipt. */
    public record ErrorNotice(ErrorCode code, String message, boolean retryable, String refId) implements Outbound {
    }

    // ---------------------------------------------------------------- files

    /**
     * FILE_OFFER from the sender. {@code recipientId} is the routing envelope: the server stores
     * the sender/recipient pair and validates every later message of the transfer against it.
     */
    public record FileOffer(String transferId, String recipientId, String filename, long sizeBytes, int chunkSize,
                            String sha256) implements Inbound {
    }

    /** FILE_OFFER as forwarded to the recipient: {@code sender_id} replaces the routing envelope. */
    public record FileOfferNotice(String transferId, String senderId, String filename, long sizeBytes, int chunkSize,
                                  String sha256) implements Outbound {
    }

    public record FileAccept(String transferId) implements Inbound, Outbound {
    }

    public record FileReject(String transferId, String reason) implements Inbound, Outbound {
    }

    public record FileChunk(String transferId, long chunkIndex, long offset, byte[] data) implements Inbound, Outbound {
        public FileChunk {
            Objects.requireNonNull(data, "data");
        }

        @Override
        public String toString() {
            return "FileChunk{" + transferId + ", index=" + chunkIndex + ", offset=" + offset + ", len=" + data.length
                    + "}";
        }
    }

    public record FileFinish(String transferId) implements Inbound, Outbound {
    }

    public record FileComplete(String transferId, String verifiedSha256) implements Inbound, Outbound {
    }

    public record FileCancel(String transferId, String reason) implements Inbound, Outbound {
    }
}
