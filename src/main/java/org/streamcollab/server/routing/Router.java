package org.streamcollab.server.routing;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.Session;

/**
 * Entry point for routed application traffic: {@code async route(sender_session_id, message)}.
 *
 * <p>The caller (the server's inbound dispatcher) has already authenticated the session and
 * checked its bound endpoint, and invokes this from the serialized lane of the message's stream,
 * so messages of one stream are routed in order while different streams proceed in parallel.
 * Heartbeat and logout are session concerns and are handled by the dispatcher, not here.
 */
public final class Router {
    private final ChatRouter chat;
    private final FileRelay files;

    public Router(ChatRouter chat, FileRelay files) {
        this.chat = chat;
        this.files = files;
    }

    public CompletionStage<RouteResult> route(Session sender, Messages.Inbound message) {
        return CompletableFuture.completedFuture(routeNow(sender, message));
    }

    /** Synchronous form used by the lane; may block only for the file relay window. */
    public RouteResult routeNow(Session sender, Messages.Inbound message) {
        return switch (message) {
            case Messages.ChatSend m -> chat.onChatSend(sender, m);
            case Messages.ChatReceipt m -> chat.onChatReceipt(sender, m);
            case Messages.FileOffer m -> files.onOffer(sender, m);
            case Messages.FileAccept m -> files.onAccept(sender, m);
            case Messages.FileReject m -> files.onReject(sender, m);
            case Messages.FileChunk m -> files.onChunk(sender, m);
            case Messages.FileFinish m -> files.onFinish(sender, m);
            case Messages.FileComplete m -> files.onComplete(sender, m);
            case Messages.FileCancel m -> files.onCancel(sender, m);
            case Messages.Heartbeat m -> RouteResult.rejected(ErrorCode.PROTOCOL_ERROR, "heartbeat is not routed");
            case Messages.Logout m -> RouteResult.rejected(ErrorCode.PROTOCOL_ERROR, "logout is not routed");
        };
    }

    public ChatRouter chat() {
        return chat;
    }

    public FileRelay files() {
        return files;
    }
}
