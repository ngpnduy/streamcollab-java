package org.streamcollab.server.app;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import javax.net.ssl.SSLContext;
import org.streamcollab.server.auth.AccountStore;
import org.streamcollab.server.sessions.ServerClock;

/**
 * Server entry point.
 *
 * <pre>
 * java -cp target/classes org.streamcollab.server.app.ServerMain [--config config/local-server.properties]
 * </pre>
 * Without {@code --config}, {@code config/local-server.properties} is used if present, otherwise
 * built-in defaults. Exit code 2 = configuration/startup error.
 */
public final class ServerMain {
    private static final System.Logger LOG = System.getLogger(ServerMain.class.getName());

    private ServerMain() {
    }

    public static void main(String[] args) throws Exception {
        Path configPath = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--config") && i + 1 < args.length) {
                configPath = Path.of(args[++i]);
            } else if (args[i].equals("--help")) {
                System.out.println("Usage: ServerMain [--config <server.properties>]");
                return;
            } else {
                System.err.println("Unknown argument: " + args[i]);
                System.exit(2);
            }
        }
        if (configPath == null && Files.exists(Path.of("config/local-server.properties"))) {
            configPath = Path.of("config/local-server.properties");
        }

        StreamCollabServer server;
        try {
            ServerConfig config = configPath != null ? ServerConfig.load(configPath) : ServerConfig.defaults();
            LOG.log(System.Logger.Level.INFO, "configuration {0}: {1}",
                    configPath != null ? configPath : "(defaults)", config.redacted());
            AccountStore accounts = AccountStore.load(config.path("accounts_path"));
            LOG.log(System.Logger.Level.INFO, "loaded {0} account(s)", accounts.size());
            SSLContext ssl = TlsContexts.serverContext(config.path("tls_keystore_path"), config.keystorePassword(),
                    config.string("tls_keystore_type"));
            TransportAdapter transport = loadTransport(config);
            server = new StreamCollabServer(config, accounts, ssl, transport, ServerClock.SYSTEM);
            server.start();
        } catch (Exception e) {
            System.err.println("Server failed to start: " + e.getMessage());
            LOG.log(System.Logger.Level.DEBUG, "startup failure", e);
            System.exit(2);
            return;
        }

        CountDownLatch stopped = new CountDownLatch(1);
        StreamCollabServer s = server;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            s.close();
            stopped.countDown();
        }, "shutdown"));
        System.out.println("StreamCollab server running (TLS control port " + s.controlPort()
                + "). Press Ctrl+C to stop.");
        stopped.await();
    }

    /** Instantiates {@code transport_adapter_class(ServerConfig)}, or the placeholder if unset. */
    static TransportAdapter loadTransport(ServerConfig config) throws ReflectiveOperationException {
        String cls = config.string("transport_adapter_class");
        if (cls.isEmpty()) {
            return new UnavailableTransport(config);
        }
        Class<?> type = Class.forName(cls);
        if (!TransportAdapter.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException(cls + " does not implement TransportAdapter");
        }
        Constructor<?> ctor = type.getConstructor(ServerConfig.class);
        return (TransportAdapter) ctor.newInstance(config);
    }
}
