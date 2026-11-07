package org.streamcollab.dev;

import org.streamcollab.client.chat.*;
import org.streamcollab.client.connection.*;
import org.streamcollab.client.httpbridge.*;

import java.time.Instant;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Development-only HTTP integration fixture. No remote authentication or UDP is performed. */
public final class MockAgent implements AutoCloseable {
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final AtomicReference<AgentBridgeApi> adapter = new AtomicReference<>();
    private final Gateway gateway = new Gateway();
    private final ChatService chat;
    private final LoopbackHttpBridge bridge;

    public MockAgent(int port) throws Exception {
        chat = new ChatService(command -> {
            // Simulated application receipts, explicitly not evidence of network delivery.
            String sessionUser = gateway.currentUserId();
            long session = gateway.session;
            timer.schedule(() -> {
                if (gateway.state() != ConnectionState.ONLINE || gateway.session != session ||
                        !java.util.Objects.equals(sessionUser, gateway.currentUserId())) return;
                adapter.get().onChatReceipt(command.messageId(), ChatMessageStatus.ACCEPTED_BY_SERVER, null, null);
                if (command.target() instanceof ChatTarget.Direct direct)
                    adapter.get().onChatReceipt(command.messageId(), ChatMessageStatus.DELIVERED_TO_RECIPIENT,
                            direct.userId(), null);
            }, 250, TimeUnit.MILLISECONDS);
            return CompletableFuture.completedFuture(null);
        }, () -> gateway.state() == ConnectionState.ONLINE);
        AgentBridgeApi api = new AgentBridgeApi(gateway, chat, new AgentEventJournal(256));
        adapter.set(api);
        try { bridge = new LoopbackHttpBridge(api, port); }
        catch (Exception failure) { timer.shutdownNow(); chat.close(); throw failure; }
    }

    private final class Gateway implements AgentBridgeApi.LoginGateway {
        private volatile ConnectionState state = ConnectionState.DISCONNECTED;
        private volatile String user;
        private volatile long session;
        @Override public ConnectionState state() { return state; }
        @Override public String mode() { return "mock"; }
        @Override public String currentUserId() { return user; }
        private void transition(ConnectionState next) {
            ConnectionState previous = state;
            state = next;
            adapter.get().onConnectionTransition(new ConnectionTransition(previous, next, Instant.now(), "MOCK_ONLY"));
        }
        @Override public CompletionStage<?> login(ServerEndpoint endpoint, LoginCredentials credentials) {
            // Any schema-valid credentials are accepted; never connect to the supplied endpoint.
            try {
                session++;
                adapter.get().onAuthenticatedUser(credentials.username());
                transition(ConnectionState.CONNECTING);
                transition(ConnectionState.AUTHENTICATING);
                user = credentials.username();
                transition(ConnectionState.ONLINE);
                return CompletableFuture.completedFuture(null);
            } finally { credentials.close(); }
        }
        @Override public void logout() {
            session++;
            user = null;
            if (state != ConnectionState.DISCONNECTED) transition(ConnectionState.DISCONNECTED);
        }
    }

    public int port() { return bridge.port(); }
    public String launchUri() { return bridge.launchUri(); }
    public String tokenForTrustedLauncher() { return bridge.tokenForTrustedLauncher(); }
    @Override public void close() {
        timer.shutdownNow();
        bridge.close();
        chat.close();
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) throw new IllegalArgumentException("Usage: MockAgent [port; default 0]");
        MockAgent agent = new MockAgent(args.length == 0 ? 0 : Integer.parseInt(args[0]));
        Runtime.getRuntime().addShutdownHook(new Thread(agent::close));
        System.out.println("DEVELOPMENT MOCK ONLY: no TLS login, UDP, presence or file service.");
        System.out.println("Private launch URL (contains token; do not share or capture in test reports):");
        // Explicit trusted-launcher output, never an HTTP endpoint or request log.
        System.out.println(agent.launchUri());
        new CountDownLatch(1).await();
    }
}
