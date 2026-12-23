package org.streamcollab.client.app;

import org.streamcollab.client.chat.*;
import org.streamcollab.client.files.*;
import org.streamcollab.shared.transport.internal.UdpTransport;
import org.streamcollab.client.httpbridge.AgentBridgeApi;
import org.streamcollab.shared.models.*;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.MessageCodec;
import org.streamcollab.shared.transport.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import static org.streamcollab.shared.models.AppMessage.MessageType.*;

/** Receives only from the authenticated server binding; transport ACK never becomes a chat receipt. */
public final class AgentDispatcher implements AutoCloseable {
    private final ReliableTransport transport;
    private final String peer, user;
    private final AgentBridgeApi api;
    private final AgentFiles files;
    private final BooleanSupplier current;
    private final Runnable sessionLost;
    private final Duration heartbeatInterval, heartbeatTimeout;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("agent-heartbeat").factory());
    private final AtomicBoolean closed = new AtomicBoolean(), started = new AtomicBoolean(), heartbeatPending = new AtomicBoolean();
    private final CompletableFuture<Integer> chatStream = new CompletableFuture<>(), controlStream = new CompletableFuture<>();
    private volatile long lastInbound = System.nanoTime();
    private volatile Thread reader;

    public AgentDispatcher(ClientSessionProvider.Binding binding, String user, AgentBridgeApi api, AgentFiles files,
            BooleanSupplier current, Runnable sessionLost, Duration interval, Duration timeout) {
        transport = Objects.requireNonNull(binding.transport()); peer = Objects.requireNonNull(binding.peerId());
        this.user = Objects.requireNonNull(user); this.api = Objects.requireNonNull(api); this.files = files;
        this.current = current; this.sessionLost = sessionLost;
        if (interval.toMillis() < 10 || timeout.compareTo(interval.multipliedBy(2)) < 0)
            throw new IllegalArgumentException("Invalid heartbeat bounds");
        heartbeatInterval = interval; heartbeatTimeout = timeout;
    }

    public void start() {
        if (!started.compareAndSet(false, true) || closed.get()) return;
        reader = Thread.ofVirtual().name("agent-dispatcher").start(() -> {
            try {
                long startupDeadline = System.nanoTime() + heartbeatTimeout.toNanos();
                controlStream.complete(transport.openStream(peer, ReliableTransport.StreamPurpose.CONTROL)
                    .toCompletableFuture().get(Math.max(1, startupDeadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                chatStream.complete(transport.openStream(peer, ReliableTransport.StreamPurpose.CHAT)
                    .toCompletableFuture().get(Math.max(1, startupDeadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                lastInbound = System.nanoTime();
                timer.scheduleAtFixedRate(this::heartbeat, heartbeatInterval.toMillis(), heartbeatInterval.toMillis(), TimeUnit.MILLISECONDS);
                if (transport instanceof UdpTransport udp) {
                    udp.consumeStreams(this::consume).whenCompleteAsync((ok, error) -> fail());
                } else {
                    while (!closed.get()) consume(transport.receive().toCompletableFuture().get())
                        .toCompletableFuture().join();
                }
            } catch (Exception failure) {
                controlStream.completeExceptionally(new IllegalStateException("SESSION_EXPIRED"));
                chatStream.completeExceptionally(new IllegalStateException("SESSION_EXPIRED"));
                fail();
            }
        });
    }

    private CompletionStage<Void> consume(TransportEvent event) {
        if (closed.get() || !current.getAsBoolean()) return CompletableFuture.completedFuture(null);
        // UdpTransport retains one receive credit per active stream until this future completes.
        return CompletableFuture.runAsync(() -> {
            if (closed.get() || !current.getAsBoolean()) return;
            if (event instanceof TransportEvent.PeerTimedOut timeout && peer.equals(timeout.peerId())) fail();
            if (event instanceof TransportEvent.StreamClosed stream && peer.equals(stream.peerId())) {
                if (stream.streamId() == controlStream.getNow(-1) || stream.streamId() == chatStream.getNow(-1)) fail();
                else files.streamClosed(stream.streamId());
            }
            if (event instanceof TransportEvent.MessageReceived message && peer.equals(message.peerId())) {
                if (message.purpose() == ReliableTransport.StreamPurpose.FILE) {
                    lastInbound = System.nanoTime();
                    try { files.receive(message); }
                    catch (Exception failure) {
                        files.streamClosed(message.streamId());
                        transport.closeStream(peer, message.streamId());
                    }
                } else dispatch(message);
            }
        }, task -> Thread.ofVirtual().name("agent-stream-event").start(task));
    }

    public CompletionStage<Void> send(ChatSendCommand command) {
        if (closed.get() || !current.getAsBoolean()) return CompletableFuture.failedFuture(new ChatFailure("SESSION_EXPIRED"));
        Target target = command.target() instanceof ChatTarget.Direct direct
            ? new Target(TargetKind.DIRECT, direct.userId()) : new Target(TargetKind.GLOBAL, null);
        var message = new AppMessage(CHAT_SEND, null, new ChatSendBody(command.messageId(), target, command.text()));
        return transmit(chatStream, command.messageId(), message);
    }

    private CompletionStage<Void> transmit(CompletableFuture<Integer> stream, String id, AppMessage message) {
        byte[] payload = MessageCodec.encodeMessage(message);
        return stream.thenCompose(number -> {
            if (closed.get() || !current.getAsBoolean()) return CompletableFuture.failedFuture(new ChatFailure("SESSION_EXPIRED"));
            return transport.send(peer, number, id, payload, Instant.now().plusSeconds(15));
        }).thenApply(receipt -> null); // PEER_RECEIVED is intentionally not ACCEPTED_BY_SERVER.
    }

    private void dispatch(TransportEvent.MessageReceived event) {
        var message = MessageCodec.decodeMessage(event.payload());
        boolean chat = event.purpose() == ReliableTransport.StreamPurpose.CHAT;
        boolean control = event.purpose() == ReliableTransport.StreamPurpose.CONTROL;
        if (!chat && !control) throw new IllegalArgumentException("Unexpected stream purpose");
        // No HTTP-supplied sender, receipt or presence enters this dispatcher.
        api.sessionUpdate(() -> !closed.get() && current.getAsBoolean(), () -> {
            switch (message.type()) {
                case CHAT_DELIVER -> {
                    if (!chat) throw new IllegalArgumentException("CHAT_DELIVER requires chat stream");
                    var body = (ChatDeliverBody) message.body();
                    ChatTarget target;
                    if (body.target().kind() == TargetKind.DIRECT) {
                        if (!user.equals(body.target().userId())) throw new IllegalArgumentException("Wrong recipient");
                        target = new ChatTarget.Direct(user);
                    } else target = new ChatTarget.Global();
                    api.onChatDelivery(new ChatDelivery(body.messageId(), body.senderId(), body.text(), Instant.ofEpochMilli(body.serverTime()), target));
                    if (target instanceof ChatTarget.Direct) {
                        var receipt = new AppMessage(CHAT_RECEIPT, null, new ChatReceiptBody(body.messageId(), user, ReceiptStatus.DELIVERED_TO_RECIPIENT));
                        transmit(controlStream, "receipt-" + UUID.randomUUID(), receipt)
                            .whenComplete((ok, failure) -> { if (failure != null) fail(); });
                    }
                }
                case CHAT_RECEIPT -> {
                    var body = (ChatReceiptBody) message.body();
                    api.onChatReceipt(body.messageId(), ChatMessageStatus.valueOf(body.status().name()), body.recipientId(), body.error() == null ? null : body.error().code());
                }
                case PRESENCE_UPDATE -> {
                    if (!control) throw new IllegalArgumentException("Presence requires control stream");
                    var body = (PresenceUpdateBody) message.body();
                    List<Map<String,Object>> users = new ArrayList<>();
                    for (var item : body.users()) users.add(Map.of("user_id", item.userId(), "display_name", item.displayName(), "status", item.status()));
                    api.onPresenceUpdate(body.revision(), users);
                }
                case UDP_BIND_OK -> {
                    if (!control) throw new IllegalArgumentException("Bind confirmation requires control stream");
                }
                case SESSION_ENDED -> { fail(); return; }
                case ERROR -> {
                    var error = (ErrorBody) message.body();
                    if (error.refId() != null)
                        api.onChatReceipt(error.refId(), ChatMessageStatus.FAILED, null, error.code());
                }
                case HEARTBEAT -> { if (!control) throw new IllegalArgumentException("Heartbeat requires control stream"); }
                default -> throw new IllegalArgumentException("Unsupported session message");
            }
            lastInbound = System.nanoTime();
        });
    }

    private void heartbeat() {
        if (closed.get()) return;
        files.expireUploads();
        if (System.nanoTime() - lastInbound >= heartbeatTimeout.toNanos()) { fail(); return; }
        if (!heartbeatPending.compareAndSet(false, true)) return;
        try {
            transmit(controlStream, "heartbeat-" + UUID.randomUUID(), new AppMessage(HEARTBEAT, null, new HeartbeatBody(System.currentTimeMillis())))
                .whenComplete((ok, failure) -> { heartbeatPending.set(false); if (failure != null) fail(); });
        } catch (RuntimeException failure) { heartbeatPending.set(false); fail(); }
    }

    private void fail() {
        if (!closed.get() && current.getAsBoolean()) sessionLost.run();
        close();
    }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        timer.shutdownNow();
        controlStream.completeExceptionally(new ChatFailure("SESSION_EXPIRED"));
        chatStream.completeExceptionally(new ChatFailure("SESSION_EXPIRED"));
        if (reader != null && reader != Thread.currentThread()) reader.interrupt();
    }
}
