package org.streamcollab.shared.models;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public class MessageSchemas {

    public record BindBody(@JsonProperty("session_id") String sessionId, String nonce, String proof)
            implements AppMessage.MessageBody {}
    public record BindOkBody(@JsonProperty("session_id") String sessionId, @JsonProperty("user_id") String userId)
            implements AppMessage.MessageBody {}
    public record LogoutBody() implements AppMessage.MessageBody {}
    public record SessionEndedBody(String reason) implements AppMessage.MessageBody {}
    public record ErrorBody(String code, String message, @JsonProperty(value="retryable", required=true) boolean retryable,
            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("ref_id") String refId)
            implements AppMessage.MessageBody {}

    // --- 1. SUPPLEMENT ENUMS ---

    public enum TargetKind { GLOBAL, DIRECT }

    public enum ReceiptStatus { ACCEPTED_BY_SERVER, DELIVERED_TO_RECIPIENT, FAILED }

    public record Target(
        @JsonProperty("kind") TargetKind kind,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("user_id") String userId
    ) {}

    public record UserSummary(
        @JsonProperty("user_id") String userId,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("status") String status
    ) {}

    // --- 2. CHAT & PRESENCE SCHEMAS ---

    public record ChatSendBody(
        @JsonProperty("message_id") String messageId,
        @JsonProperty("target") Target target,
        @JsonProperty("text") String text
    ) implements AppMessage.MessageBody {}

    public record ChatDeliverBody(
        @JsonProperty("message_id") String messageId,
        @JsonProperty("sender_id") String senderId,
        @JsonProperty("text") String text,
        @JsonProperty(value = "server_time", required = true) long serverTime,
        @JsonProperty("target") Target target
    ) implements AppMessage.MessageBody {
        /** Source compatibility only; real delivery encoding requires target metadata. */
        public ChatDeliverBody(String messageId, String senderId, String text, long serverTime) {
            this(messageId, senderId, text, serverTime, null);
        }
    }

    public record ReceiptError(String code) {}

    public record ChatReceiptBody(
        @JsonProperty("message_id") String messageId,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("recipient_id") String recipientId,
        @JsonProperty("status") ReceiptStatus status,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("error") ReceiptError error
    ) implements AppMessage.MessageBody {
        public ChatReceiptBody(String messageId, String recipientId, ReceiptStatus status) {
            this(messageId, recipientId, status, null);
        }
    }

    public record PresenceUpdateBody(
        @JsonProperty(value = "revision", required = true) long revision,
        @JsonProperty("users") List<UserSummary> users
    ) implements AppMessage.MessageBody {}

    public record HeartbeatBody(
        @JsonProperty(value = "timestamp", required = true) long timestamp
    ) implements AppMessage.MessageBody {}

    // --- 3. FILE TRANSFER SCHEMAS ---

    public record FileOfferBody(
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("filename") String filename,
        @JsonProperty(value = "size_bytes", required = true) long sizeBytes,
        @JsonProperty(value = "chunk_size", required = true) int chunkSize,
        @JsonProperty("sha256") String sha256,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("sender_id") String senderId
    ) implements AppMessage.MessageBody {
        public FileOfferBody(String transferId, String filename, long sizeBytes, int chunkSize, String sha256) {
            this(transferId, filename, sizeBytes, chunkSize, sha256, null);
        }
    }

    public record FileAcceptBody(
        @JsonProperty("transfer_id") String transferId
    ) implements AppMessage.MessageBody {}

    public record FileRejectBody(
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("reason") String reason
    ) implements AppMessage.MessageBody {}

    public record FileChunkBody(
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty(value = "chunk_index", required = true) long chunkIndex,
        @JsonProperty(value = "offset", required = true) long offset
        // field 'data' (byte[]) is deliberately excluded from this schema JSON
        // because file chunk is not Base64 encoded on UDP
        // MessageCodec will handle appending raw bytes in this metadata
    ) implements AppMessage.MessageBody {}

    public record FileFinishBody(
        @JsonProperty("transfer_id") String transferId
    ) implements AppMessage.MessageBody {}

    public record FileCompleteBody(
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("verified_sha256") String verifiedSha256
    ) implements AppMessage.MessageBody {}

    public record FileCancelBody(
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("reason") String reason
    ) implements AppMessage.MessageBody {}
}
