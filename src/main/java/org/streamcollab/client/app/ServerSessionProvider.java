package org.streamcollab.client.app;

import java.net.*;
import org.streamcollab.shared.congestion.CubicController;
import java.time.Duration;
import java.util.function.Function;
import org.streamcollab.shared.transport.TransportFeedback;
import org.streamcollab.shared.transport.internal.DatagramIo;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.streamcollab.client.connection.*;
import org.streamcollab.server.app.ControlFraming;
import org.streamcollab.server.app.Json;
import org.streamcollab.server.sessions.BindingProof;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.security.*;

/** Client half of the team server's TLS login and authenticated UDP bootstrap. */
public final class ServerSessionProvider implements ClientSessionProvider {
    private final DatagramIo.Factory sockets;
    private final Function<String, TransportFeedback> controllers;

    public ServerSessionProvider() {
        this(DatagramIo::new,
                peer -> new CubicController());
    }

    public ServerSessionProvider(DatagramIo.Factory sockets,
            Function<String, TransportFeedback> controllers) {
        this.sockets = Objects.requireNonNull(sockets);
        this.controllers = Objects.requireNonNull(controllers);
    }

    private static final class Login implements Identity {
        final VerifiedControlChannel channel;
        final AtomicBoolean closed = new AtomicBoolean();
        final String user, session;
        final int wireId, port, timeoutMs;
        final Duration interval, expiry;
        final byte[] bindKey, material;
        final AtomicBoolean used = new AtomicBoolean();

        Login(VerifiedControlChannel channel, Json.Obj body) {
            this.channel = channel;
            user = body.str("user_id");
            session = body.str("session_id");
            wireId = body.integer("wire_session_id");
            port = body.integer("udp_port");
            timeoutMs = body.integer("udp_bind_timeout_ms");
            interval = Duration.ofMillis(body.integer("heartbeat_interval_ms"));
            expiry = Duration.ofMillis(body.integer("session_timeout_ms"));
            if (interval.toMillis() < 10 || expiry.compareTo(interval.multipliedBy(2)) < 0)
                throw new IllegalArgumentException("Invalid heartbeat parameters");
            if (wireId < 1 || port < 1 || port > 65535 || timeoutMs < 1)
                throw new IllegalArgumentException("Invalid UDP binding parameters");
            bindKey = Base64.getUrlDecoder().decode(body.str("bind_key"));
            material = Base64.getUrlDecoder().decode(body.str("key_material"));
        }
        public Duration heartbeatInterval(Duration fallback) { return interval; }
        public Duration sessionTimeout(Duration fallback) { return expiry; }
        public String userId() { return user; }
        public String sessionId() { return session; }
        public void close() throws java.io.IOException {
            if (!closed.compareAndSet(false, true)) return;
            clearSecrets();
            ControlFraming.writeMessage(channel.output(), "LOGOUT", UUID.randomUUID().toString(),
                    Json.obj("session_id", session), ProtocolLimits.MAX_APP_MESSAGE_BYTES);
        }
        void clearSecrets() { Arrays.fill(bindKey, (byte)0); Arrays.fill(material, (byte)0); }
    }

    private static Json.Obj request(VerifiedControlChannel channel, String type, Map<String,Object> body,
                                    String expected) throws Exception {
        String id = UUID.randomUUID().toString();
        ControlFraming.writeMessage(channel.output(), type, id, body, ProtocolLimits.MAX_APP_MESSAGE_BYTES);
        var frame = ControlFraming.readFrame(channel.input(), ProtocolLimits.MAX_APP_MESSAGE_BYTES);
        if (frame == null) throw new java.io.EOFException("Server closed the control channel");
        var reply = new Json.Obj(Json.parseObject(frame));
        if (!id.equals(reply.str("request_id"))) throw new ConnectionFailure("PROTOCOL_ERROR");
        if ("ERROR".equals(reply.str("type"))) throw new ConnectionFailure(reply.obj("body").str("code"));
        if (!expected.equals(reply.str("type"))) throw new ConnectionFailure("PROTOCOL_ERROR");
        return reply.obj("body");
    }

    @Override public Identity authenticate(ServerEndpoint endpoint, VerifiedControlChannel channel,
                                           LoginCredentials credentials) throws Exception {
        var hello = request(channel, "HELLO", Json.obj("protocol_version", 1L), "HELLO_ACK");
        if (hello.integer("protocol_version") != 1 || !hello.bool("udp_available"))
            throw new ConnectionFailure("UDP_UNAVAILABLE");
        char[] password = credentials.copyPassword();
        try {
            return new Login(channel, request(channel, "LOGIN", Json.obj("username", credentials.username(),
                    "password", new String(password)), "LOGIN_OK"));
        } finally { Arrays.fill(password, '\0'); }
    }

    @Override public Binding bind(ServerEndpoint endpoint, VerifiedControlChannel channel, Identity identity) throws Exception {
        var login = (Login)identity;
        if (!login.used.compareAndSet(false, true)) throw new ConnectionFailure("FRESH_LOGIN_REQUIRED");
        var remote = new InetSocketAddress(endpoint.host(), login.port);
        DatagramSocket socket = null;
        try {
            socket = connectUdp(remote);
            verify(socket, login);
            socket.setSoTimeout(0);
            return SecureUdpBinding.fromVerifiedEndpoint("server", socket, remote, login.wireId, login.session,
                    login.material, PeerRole.CLIENT, controllers.apply(login.session), sockets);
        } catch (Exception failure) { if (socket != null) socket.close(); throw failure; }
        finally { login.clearSecrets(); }
    }

    private static DatagramSocket connectUdp(InetSocketAddress remote) throws SocketException {
        for (int attempt = 1; ; attempt++) {
            var socket = new DatagramSocket();
            try {
                socket.connect(remote);
                return socket;
            } catch (BindException collision) {
                // Concurrent connects can collide on an ephemeral port. Retry with a fresh socket
                // before sending the authenticated bind or consuming any session key material.
                socket.close();
                if (attempt == 3) throw collision;
            } catch (SocketException | RuntimeException failure) {
                socket.close();
                throw failure;
            }
        }
    }

    private static void verify(DatagramSocket socket, Login login) throws Exception {
        String nonce = UUID.randomUUID().toString();
        var body = new BindBody(login.session, nonce, BindingProof.compute(login.bindKey, login.session, nonce));
        var bind = new AppMessage(AppMessage.MessageType.UDP_BIND, null, body);
        try (var crypto = UdpSessionCrypto.install(login.material, "bind:" + login.session, PeerRole.CLIENT)) {
            var packets = new AuthenticatedDatagrams(login.wireId, crypto);
            byte[] request = packets.sealBinding(0, MessageCodec.encodeMessage(bind));
            byte[] buffer = new byte[ProtocolLimits.MAX_UDP_PAYLOAD_BYTES + 1];
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(login.timeoutMs);
            long nextSend = System.nanoTime();
            while (System.nanoTime() - deadline < 0) {
                long now = System.nanoTime();
                if (now - nextSend >= 0) {
                    socket.send(new DatagramPacket(request, request.length));
                    nextSend = now + TimeUnit.MILLISECONDS.toNanos(250);
                }
                long remaining = Math.min(deadline - now, nextSend - now);
                socket.setSoTimeout((int)Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                var packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                    if (packet.getLength() > ProtocolLimits.MAX_UDP_PAYLOAD_BYTES) continue;
                    var reply = MessageCodec.decodeMessage(packets.openBinding(Arrays.copyOf(buffer, packet.getLength())));
                    if (reply.body() instanceof BindOkBody ok && login.session.equals(ok.sessionId()) &&
                            login.user.equals(ok.userId())) return;
                } catch (SocketTimeoutException | GeneralSecurityException | IllegalArgumentException |
                         org.streamcollab.shared.protocol.ProtocolException ignored) {
                    // An application datagram can arrive before the bootstrap response.
                }
            }
            throw new ConnectionFailure("UDP_BIND_TIMEOUT");
        }
    }
}
