package org.streamcollab.client.app;

import org.streamcollab.client.chat.*;
import org.streamcollab.client.connection.*;
import org.streamcollab.client.httpbridge.*;
import org.streamcollab.client.files.AgentFiles;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;
import java.time.*;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runnable client orchestration. No fake login, receipts or server handshake in this entry point. */
public final class ClientAgent implements AutoCloseable {
    private final Gateway gateway;
    private final ChatService chat;
    private final AgentBridgeApi api;
    private final LoopbackHttpBridge bridge;

    public ClientAgent(ClientSessionProvider provider, ControlChannelFactory tls, int port,
                       Duration heartbeatInterval, Duration heartbeatTimeout) throws Exception {
        gateway = new Gateway(provider, Objects.requireNonNull(tls), heartbeatInterval, heartbeatTimeout);
        chat = new ChatService(command -> {
            var context = gateway.current;
            if (context == null || !context.active || context.dispatcher == null)
                return CompletableFuture.failedFuture(new ChatFailure("SESSION_EXPIRED"));
            return context.dispatcher.send(command);
        }, () -> gateway.state() == ConnectionState.ONLINE);
        api = new AgentBridgeApi(gateway, chat, new AgentEventJournal(256));
        try { bridge = new LoopbackHttpBridge(api, port); }
        catch (Exception failure) { chat.close(); throw failure; }
    }
    public int port() { return bridge.port(); }
    public String launchUri() { return bridge.launchUri(); }
    public String tokenForTrustedLauncher() { return bridge.tokenForTrustedLauncher(); }
    @Override public void close() {
        api.sessionUpdate(() -> true, () -> { gateway.logout(); api.onSessionLost(); });
        bridge.close(); chat.close();
    }

    private static final class Context {
        volatile ClientConnectionSupervisor supervisor;
        volatile ClientSessionProvider.Identity identity;
        volatile AgentDispatcher dispatcher;
        volatile boolean active;
        volatile AgentFiles files;
        void retireFiles() {
            var service = files;
            files = null;
            if (service == null) return;
            service.retire();
            Thread.ofVirtual().name("agent-file-cleanup").start(() -> {
                try { service.close(); }
                catch (RuntimeException failure) {
                    System.getLogger(ClientAgent.class.getName()).log(System.Logger.Level.WARNING, "File session cleanup failed");
                }
            });
        }
        void close() {
            active = false;
            if (dispatcher != null) dispatcher.close();
            retireFiles();
            if (supervisor != null) supervisor.close();
        }
    }
    private final class Gateway implements AgentBridgeApi.LoginGateway {
        private final ClientSessionProvider provider;
        private final ControlChannelFactory tls;
        private final Duration interval, timeout;
        private volatile Context current;
        Gateway(ClientSessionProvider provider, ControlChannelFactory tls, Duration interval, Duration timeout) {
            this.provider = provider; this.tls = tls; this.interval = interval; this.timeout = timeout;
            if (interval.toMillis() < 10 || timeout.compareTo(interval.multipliedBy(2)) < 0)
                throw new IllegalArgumentException("Invalid heartbeat configuration");
        }
        @Override public ConnectionState state() {
            var context = current;
            if (context == null || context.supervisor == null) return ConnectionState.DISCONNECTED;
            ConnectionState state = context.supervisor.state();
            return state == ConnectionState.ONLINE && !context.active ? ConnectionState.AUTHENTICATING : state;
        }
        @Override public String currentUserId() {
            var context = current;
            return context != null && context.identity != null && state() == ConnectionState.ONLINE ? context.identity.userId() : null;
        }
        @Override public AgentFiles files() {
            var context = current;
            return context != null && context.active ? context.files : null;
        }
        @Override public boolean fileServiceSupported() { return provider != null; }
        @Override public boolean sessionProviderReady() { return provider != null; }
        @Override public CompletionStage<?> login(ServerEndpoint endpoint, LoginCredentials credentials) {
            // Invoked under the API boundary; each login/reconnect owns a fresh supervisor and keys.
            if (provider == null) { credentials.close(); throw new ApiProblem(503, "SESSION_PROVIDER_NOT_READY", false); }
            logout();
            api.onSessionLost();
            var context = new Context();
            current = context;
            context.supervisor = new ClientConnectionSupervisor(endpoint, tls, (channel, creds) -> {
                var identity = Objects.requireNonNull(provider.authenticate(endpoint, channel, creds));
                if (identity.userId() == null || identity.userId().isBlank() ||
                        identity.userId().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 128 ||
                        identity.userId().chars().anyMatch(Character::isISOControl)) {
                    identity.close(); throw new ConnectionFailure("AUTH_FAILED");
                }
                context.identity = identity;
                api.sessionUpdate(() -> current == context, () -> api.onAuthenticatedUser(identity.userId()));
                return identity;
            }, (channel, identity) -> {
                var binding = Objects.requireNonNull(provider.bind(endpoint, channel, (ClientSessionProvider.Identity) identity));
                AgentFiles files;
                try {
                    files = new AgentFiles(context.identity.userId(),
                            Path.of(System.getProperty("user.home"), ".streamcollab", "file-sessions"),
                            binding.transport(), binding.peerId());
                } catch (Exception failure) { binding.close(); throw failure; }
                AtomicBoolean registered = new AtomicBoolean();
                try {
                    api.sessionUpdate(() -> current == context, () -> {
                        context.dispatcher = new AgentDispatcher(binding, context.identity.userId(), api, files,
                            () -> current == context && context.active,
                            () -> lose(context), context.identity.heartbeatInterval(interval),
                            context.identity.sessionTimeout(timeout));
                        context.files = files;
                        registered.set(true);
                    });
                } catch (RuntimeException failure) { binding.close(); files.close(); throw failure; }
                if (!registered.get()) { binding.close(); files.close(); throw new CancellationException(); }
                return binding;
            }, transition -> api.sessionUpdate(() -> current == context, () -> {
                if (transition.current() == ConnectionState.ONLINE) activate(context);
                api.onConnectionTransition(transition);
            }), 0);
            return context.supervisor.login(credentials).thenApply(state -> {
                api.sessionUpdate(() -> current == context, () -> activate(context));
                return state;
            });
        }
        private void activate(Context context) {
            if (context.supervisor.state() != ConnectionState.ONLINE || context.dispatcher == null) return;
            context.active = true;
            context.dispatcher.start();
        }
        private void lose(Context context) {
            api.sessionUpdate(() -> current == context && context.active, () -> {
                api.onSessionLost();
                context.active = false;
                context.retireFiles();
                context.dispatcher.close();
                context.supervisor.onSessionLost();
            });
        }
        @Override public void logout() {
            var context = current;
            ConnectionState previous = state();
            if (context != null) api.onSessionLost();
            current = null; // invalidate late auth/UDP/event completions before cleanup
            if (context != null) context.close();
            if (previous != ConnectionState.DISCONNECTED) api.onConnectionTransition(new ConnectionTransition(
                previous, ConnectionState.DISCONNECTED, Instant.now(), "LOGOUT"));
        }
    }

    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? 0 : Integer.parseInt(args[0]);
        if (args.length > 1) throw new IllegalArgumentException("Usage: ClientAgent [http-port]");
        var providers = ServiceLoader.load(ClientSessionProvider.class).iterator();
        ClientSessionProvider provider = providers.hasNext() ? providers.next() : null;
        if (providers.hasNext()) throw new IllegalStateException("Configure exactly one ClientSessionProvider");
        var tls = new TlsControlChannelFactory(SSLContext.getDefault(), Duration.ofSeconds(5), Duration.ofSeconds(10));
        var agent = new ClientAgent(provider, tls, port, Duration.ofSeconds(5), Duration.ofSeconds(15));
        Runtime.getRuntime().addShutdownHook(new Thread(agent::close));
        System.out.println(provider == null ? "Session provider unavailable: login returns SESSION_PROVIDER_NOT_READY."
            : "Client Agent: verified TLS and authenticated session provider; no simulated receipts.");
        System.out.println("Private launcher URL (do not share or record):");
        System.out.println(agent.launchUri());
        new CountDownLatch(1).await();
    }
}
