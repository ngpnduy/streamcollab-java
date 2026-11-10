package org.streamcollab.shared.models;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

public record AppMessage(
    @JsonProperty("type")
    MessageType type,

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("request_id")
    String requestId,

    @JsonProperty("body")
    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXTERNAL_PROPERTY,
        property = "type"
    )
    @JsonSubTypes({
        @JsonSubTypes.Type(value = MessageSchemas.BindBody.class, name = "UDP_BIND"),
        @JsonSubTypes.Type(value = MessageSchemas.BindOkBody.class, name = "UDP_BIND_OK"),
        @JsonSubTypes.Type(value = MessageSchemas.LogoutBody.class, name = "LOGOUT"),
        @JsonSubTypes.Type(value = MessageSchemas.SessionEndedBody.class, name = "SESSION_ENDED"),
        @JsonSubTypes.Type(value = MessageSchemas.ErrorBody.class, name = "ERROR"),

        @JsonSubTypes.Type(value = ChatSendBody.class, name = "CHAT_SEND"),
        @JsonSubTypes.Type(value = ChatDeliverBody.class, name = "CHAT_DELIVER"),
        @JsonSubTypes.Type(value = ChatReceiptBody.class, name = "CHAT_RECEIPT"),
        @JsonSubTypes.Type(value = PresenceUpdateBody.class, name = "PRESENCE_UPDATE"),
        @JsonSubTypes.Type(value = HeartbeatBody.class, name = "HEARTBEAT"),
        @JsonSubTypes.Type(value = FileOfferBody.class, name = "FILE_OFFER"),
        @JsonSubTypes.Type(value = FileAcceptBody.class, name = "FILE_ACCEPT"),
        @JsonSubTypes.Type(value = FileRejectBody.class, name = "FILE_REJECT"),
        @JsonSubTypes.Type(value = FileChunkBody.class, name = "FILE_CHUNK"),
        @JsonSubTypes.Type(value = FileFinishBody.class, name = "FILE_FINISH"),
        @JsonSubTypes.Type(value = FileCompleteBody.class, name = "FILE_COMPLETE"),
        @JsonSubTypes.Type(value = FileCancelBody.class, name = "FILE_CANCEL")

    })
    MessageBody body,

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("recipient_id")
    String recipientId
) {
    public AppMessage(MessageType type, String requestId, MessageBody body) {
        this(type, requestId, body, null);
    }

    public enum MessageType {
        UDP_BIND, UDP_BIND_OK, LOGOUT, SESSION_ENDED, ERROR,
        CHAT_SEND,
        CHAT_DELIVER,
        CHAT_RECEIPT,
        PRESENCE_UPDATE,
        HEARTBEAT,
        FILE_OFFER,
        FILE_ACCEPT,
        FILE_REJECT,
        FILE_CHUNK,
        FILE_FINISH,
        FILE_COMPLETE,
        FILE_CANCEL
    }

    public interface MessageBody {
        // Strict schema for each type is implemented in Message.Schemas.java.
    }
}
