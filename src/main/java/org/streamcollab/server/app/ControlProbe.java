package org.streamcollab.server.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Console;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * Diagnostic TLS client for the server's control channel (demonstrates assignment steps 2-3
 * before the Client Agent exists). Verifies the server certificate against a truststore and
 * checks the host name; there is no trust-all option.
 *
 * <pre>
 * java -cp target/classes org.streamcollab.server.app.ControlProbe \
 *      --host localhost --port 9000 --truststore config/certs/client-truststore.p12 --user alice [--logout]
 * </pre>
 * Password: {@code STREAMCOLLAB_PROBE_PASSWORD} or console prompt. Truststore password:
 * {@code STREAMCOLLAB_TRUSTSTORE_PASSWORD} (default {@code changeit}; it only protects public
 * certificates). Secrets in LOGIN_OK are redacted in the output.
 */
public final class ControlProbe {
    private ControlProbe() {
    }

    public static void main(String[] args) throws Exception {
        String host = "localhost";
        int port = 9000;
        Path truststore = Path.of("config/certs/client-truststore.p12");
        String user = null;
        boolean logout = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--truststore" -> truststore = Path.of(args[++i]);
                case "--user" -> user = args[++i];
                case "--logout" -> logout = true;
                default -> {
                    System.err.println("Unknown argument " + args[i]);
                    System.exit(2);
                }
            }
        }
        String tsPw = System.getenv().getOrDefault("STREAMCOLLAB_TRUSTSTORE_PASSWORD", "changeit");
        SSLContext ctx = clientContext(truststore, tsPw.toCharArray());

        try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket(host, port)) {
            SSLParameters params = socket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS"); // verify server identity (host name/SAN)
            socket.setSSLParameters(params);
            socket.setSoTimeout(15_000);
            socket.startHandshake();
            System.out.println("TLS OK: " + socket.getSession().getProtocol() + " "
                    + socket.getSession().getCipherSuite() + " peer=" + socket.getSession().getPeerPrincipal());
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            ControlFraming.writeMessage(out, "HELLO", "r1", Json.obj("protocol_version", 1L,
                    "client_name", "control-probe"), ControlFraming.DEFAULT_MAX_FRAME_BYTES);
            System.out.println("<- " + ControlFraming.readFrame(in, ControlFraming.DEFAULT_MAX_FRAME_BYTES));
            if (user == null) {
                return;
            }
            char[] password = readPassword(user);
            ControlFraming.writeMessage(out, "LOGIN", "r2", Json.obj("username", user, "password",
                    new String(password)), ControlFraming.DEFAULT_MAX_FRAME_BYTES);
            java.util.Arrays.fill(password, '\0');
            Map<String, Object> reply = Json.parseObject(ControlFraming.readFrame(in,
                    ControlFraming.DEFAULT_MAX_FRAME_BYTES));
            Object body = reply.get("body");
            if (body instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> b = (Map<String, Object>) m;
                if (b.containsKey("bind_key")) {
                    b.put("bind_key", "<redacted>");
                }
                if (b.containsKey("key_material")) {
                    b.put("key_material", "<redacted>");
                }
            }
            System.out.println("<- " + Json.write(reply));
            if (logout && "LOGIN_OK".equals(reply.get("type"))) {
                String sid = (String) ((Map<?, ?>) reply.get("body")).get("session_id");
                ControlFraming.writeMessage(out, "LOGOUT", "r3", Json.obj("session_id", sid),
                        ControlFraming.DEFAULT_MAX_FRAME_BYTES);
                System.out.println("<- " + ControlFraming.readFrame(in, ControlFraming.DEFAULT_MAX_FRAME_BYTES));
            }
        }
    }

    static SSLContext clientContext(Path truststore, char[] password) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(truststore)) {
            ts.load(in, password);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static char[] readPassword(String user) {
        String env = System.getenv("STREAMCOLLAB_PROBE_PASSWORD");
        if (env != null) {
            return env.toCharArray();
        }
        Console c = System.console();
        if (c == null) {
            throw new IllegalStateException("No console; set STREAMCOLLAB_PROBE_PASSWORD");
        }
        return c.readPassword("Password for %s: ", user);
    }
}
