package org.streamcollab.server.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.streamcollab.server.auth.AuthResult;
import org.streamcollab.server.auth.Authenticator;
import org.streamcollab.server.sessions.EndReason;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerClock;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.server.sessions.Session;
import org.streamcollab.server.sessions.SessionManager;

/**
 * TCP/TLS control listener: handshake (assignment step 2), login and session setup (step 3).
 * Protocol details are in {@code docs/server.md}.
 *
 * <pre>
 * C: HELLO  {protocol_version}          S: HELLO_ACK {protocol_version, server_instance_id, udp_port, ...}
 * C: LOGIN  {username, password}        S: LOGIN_OK  {user_id, session_id, bind_key, key_material, ...}
 *                                          | ERROR {code: AUTH_FAILED | BACKPRESSURE | ...}
 * C: PING   {}                          S: PONG {server_time}
 * C: LOGOUT {session_id}                S: LOGOUT_OK {}
 * </pre>
 *
 * <p>Concurrency: one virtual thread accepts; each connection runs on its own virtual thread.
 * Admission is bounded by {@code max_control_connections} (excess connections are closed
 * immediately). Socket timeouts bound the TLS handshake and idle time, so a stalled peer cannot
 * hold a slot forever. All I/O failures are contained to their connection.
 */
public final class ControlServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(ControlServer.class.getName());
    public static final int PROTOCOL_VERSION = 1;
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final ServerConfig config;
    private final SSLContext sslContext;
    private final Authenticator authenticator;
    private final SessionManager sessions;
    private final TransportAdapter transport;
    private final ServerClock clock;
    private final String instanceId;
    private final java.security.SecureRandom random;
    private final Semaphore connectionPermits;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final int maxFrame;

    private volatile SSLServerSocket serverSocket;
    private volatile boolean running;

    public ControlServer(ServerConfig config, SSLContext sslContext, Authenticator authenticator,
                         SessionManager sessions, TransportAdapter transport, ServerClock clock, String instanceId,
                         java.security.SecureRandom random) {
        this.config = config;
        this.sslContext = sslContext;
        this.authenticator = authenticator;
        this.sessions = sessions;
        this.transport = transport;
        this.clock = clock;
        this.instanceId = instanceId;
        this.random = random;
        this.connectionPermits = new Semaphore(config.intValue("max_control_connections"));
        this.maxFrame = config.intValue("control_max_frame_bytes");
    }

    /** Binds and starts accepting. Port 0 selects an ephemeral port (tests). */
    public void start() throws IOException {
        SSLServerSocket ss = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket();
        TlsContexts.harden(ss);
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName(config.bindAddress()), config.tcpPort()), 128);
        serverSocket = ss;
        running = true;
        Thread.ofVirtual().name("control-accept").start(this::acceptLoop);
        LOG.log(System.Logger.Level.INFO, "TLS control server listening on {0}", ss.getLocalSocketAddress());
    }

    public int localPort() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            Socket s;
            try {
                s = serverSocket.accept();
            } catch (IOException e) {
                if (running) {
                    LOG.log(System.Logger.Level.WARNING, "accept failed: {0}", e.toString());
                    continue;
                }
                return;
            }
            if (!connectionPermits.tryAcquire()) {
                LOG.log(System.Logger.Level.WARNING, "control connection limit reached; closing {0}",
                        s.getRemoteSocketAddress());
                closeQuietly(s);
                continue;
            }
            open.add(s);
            Thread.ofVirtual().name("control-conn").start(() -> {
                try {
                    serve((SSLSocket) s);
                } finally {
                    open.remove(s);
                    closeQuietly(s);
                    connectionPermits.release();
                }
            });
        }
    }

    /** Per-connection protocol state; confined to the connection's virtual thread. */
    private final class Conn {
        final SSLSocket socket;
        final InetSocketAddress remote;
        final InputStream in;
        final OutputStream out;
        boolean helloDone;
        String sessionId;

        Conn(SSLSocket socket) throws IOException {
            this.socket = socket;
            this.remote = (InetSocketAddress) socket.getRemoteSocketAddress();
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = new BufferedOutputStream(socket.getOutputStream());
        }

        void send(String type, String requestId, Map<String, Object> body) throws IOException {
            ControlFraming.writeMessage(out, type, requestId, body, maxFrame);
        }

        void error(String requestId, ErrorCode code, String message, boolean retryable) throws IOException {
            send("ERROR", requestId, Json.obj("code", code.name(), "message", message, "retryable", retryable));
        }
    }

    private void serve(SSLSocket socket) {
        Conn c = null;
        try {
            socket.setSoTimeout(config.intValue("control_handshake_timeout_ms"));
            socket.startHandshake();
            socket.setSoTimeout(config.intValue("control_idle_timeout_ms"));
            socket.setTcpNoDelay(true);
            c = new Conn(socket);
            LOG.log(System.Logger.Level.DEBUG, "TLS connection from {0} ({1})", c.remote,
                    socket.getSession().getProtocol());
            while (running) {
                String frame = ControlFraming.readFrame(c.in, maxFrame);
                if (frame == null) {
                    return; // peer closed cleanly
                }
                if (!handleFrame(c, frame)) {
                    return;
                }
            }
        } catch (SocketTimeoutException e) {
            LOG.log(System.Logger.Level.DEBUG, "control connection {0} timed out", socket.getRemoteSocketAddress());
        } catch (ControlFraming.FramingException e) {
            LOG.log(System.Logger.Level.WARNING, "framing error from {0}: {1}", socket.getRemoteSocketAddress(),
                    e.getMessage());
            if (c != null) {
                try {
                    c.error(null, ErrorCode.PROTOCOL_ERROR, e.getMessage(), false);
                } catch (IOException ignored) {
                    // connection is being closed anyway
                }
            }
        } catch (SSLException e) {
            LOG.log(System.Logger.Level.INFO, "TLS failure from {0}: {1}", socket.getRemoteSocketAddress(),
                    e.getMessage());
        } catch (SocketException e) {
            LOG.log(System.Logger.Level.DEBUG, "control connection {0} reset: {1}", socket.getRemoteSocketAddress(),
                    e.getMessage());
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "control connection error from " + socket.getRemoteSocketAddress(), e);
        }
    }

    /** @return false to close the connection */
    private boolean handleFrame(Conn c, String frame) throws IOException {
        String type;
        String requestId;
        Json.Obj body;
        try {
            Json.Obj env = new Json.Obj(Json.parseObject(frame)).only("type", "request_id", "body");
            type = env.str("type");
            requestId = env.optStr("request_id");
            if (requestId != null && requestId.length() > 64) {
                throw new IllegalArgumentException("request_id too long");
            }
            body = env.optObj("body");
        } catch (Json.ParseException | IllegalArgumentException e) {
            c.error(null, ErrorCode.PROTOCOL_ERROR, "malformed control message: " + e.getMessage(), false);
            return false;
        }
        try {
            switch (type) {
                case "HELLO" -> {
                    return hello(c, requestId, body);
                }
                case "LOGIN" -> {
                    return login(c, requestId, body);
                }
                case "LOGOUT" -> {
                    return logout(c, requestId, body);
                }
                case "PING" -> {
                    c.send("PONG", requestId, Json.obj("server_time", clock.now().toString()));
                    return true;
                }
                default -> {
                    c.error(requestId, ErrorCode.PROTOCOL_ERROR, "unknown control message type", false);
                    return false;
                }
            }
        } catch (IllegalArgumentException e) {
            c.error(requestId, ErrorCode.INVALID_REQUEST, e.getMessage(), false);
            return true;
        }
    }

    private boolean hello(Conn c, String requestId, Json.Obj body) throws IOException {
        body.only("protocol_version", "client_name");
        long version = body.lng("protocol_version");
        if (version != PROTOCOL_VERSION) {
            c.error(requestId, ErrorCode.PROTOCOL_ERROR, "unsupported protocol_version; server speaks "
                    + PROTOCOL_VERSION, false);
            return false;
        }
        c.helloDone = true;
        c.send("HELLO_ACK", requestId, Json.obj(
                "protocol_version", (long) PROTOCOL_VERSION,
                "server_name", "streamcollab-server",
                "server_instance_id", instanceId,
                "server_time", clock.now().toString(),
                "udp_port", (long) transport.localPort(config.udpPort()),
                "udp_available", transport.operational(),
                "max_udp_payload_bytes", config.longValue("max_udp_payload_bytes"),
                "heartbeat_interval_ms", config.longValue("heartbeat_interval_ms"),
                "session_timeout_ms", config.longValue("session_timeout_ms")));
        return true;
    }

    private boolean login(Conn c, String requestId, Json.Obj body) throws IOException {
        if (!c.helloDone) {
            c.error(requestId, ErrorCode.PROTOCOL_ERROR, "HELLO required before LOGIN", false);
            return false;
        }
        if (c.sessionId != null) {
            c.error(requestId, ErrorCode.INVALID_REQUEST, "already logged in on this connection", false);
            return true;
        }
        body.only("username", "password");
        String username = body.str("username");
        char[] password = body.str("password").toCharArray();
        Session session = null;
        byte[] keyMaterial = new byte[32];
        byte[] bindKey = null;
        try {
            AuthResult auth = authenticator.authenticate(username, password, c.remote.getAddress());
            session = sessions.create(auth.userId(), auth.displayName(), c.remote);
            random.nextBytes(keyMaterial);
            try {
                transport.installSessionKeys(session, keyMaterial);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "installing session keys failed", e);
                sessions.expire(session.sessionId(), EndReason.TRANSPORT_TIMEOUT);
                throw new ServerException(ErrorCode.IO_ERROR, "Could not set up the UDP session.", true);
            }
            bindKey = session.bindKeyCopy();
            c.sessionId = session.sessionId();
            c.send("LOGIN_OK", requestId, Json.obj(
                    "user_id", session.userId(),
                    "display_name", session.displayName(),
                    "session_id", session.sessionId(),
                    "wire_session_id", (long) session.wireSessionId(),
                    "server_instance_id", instanceId,
                    "udp_port", (long) transport.localPort(config.udpPort()),
                    "bind_key", B64.encodeToString(bindKey),
                    "key_material", B64.encodeToString(keyMaterial),
                    "heartbeat_interval_ms", config.longValue("heartbeat_interval_ms"),
                    "session_timeout_ms", config.longValue("session_timeout_ms"),
                    "udp_bind_timeout_ms", config.longValue("udp_bind_timeout_ms")));
            LOG.log(System.Logger.Level.INFO, "login ok: {0} from {1}", session.userId(), c.remote);
            return true;
        } catch (ServerException e) {
            c.error(requestId, e.code(), e.getMessage(), e.retryable());
            return true;
        } finally {
            Arrays.fill(password, '\0');
            Arrays.fill(keyMaterial, (byte) 0);
            if (bindKey != null) {
                Arrays.fill(bindKey, (byte) 0);
            }
        }
    }

    private boolean logout(Conn c, String requestId, Json.Obj body) throws IOException {
        body.only("session_id");
        String sid = body.str("session_id");
        if (c.sessionId == null || !c.sessionId.equals(sid)) {
            c.error(requestId, ErrorCode.INVALID_REQUEST, "LOGOUT must use the session created on this connection",
                    false);
            return true;
        }
        sessions.expire(sid, EndReason.LOGOUT);
        c.sessionId = null;
        c.send("LOGOUT_OK", requestId, Json.obj());
        return true;
    }

    @Override
    public void close() {
        running = false;
        SSLServerSocket ss = serverSocket;
        if (ss != null) {
            closeQuietly(ss);
        }
        open.forEach(ControlServer::closeQuietly);
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // best effort
        }
    }
}
