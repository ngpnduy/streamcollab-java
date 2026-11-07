package org.streamcollab.server.app;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Builds the server-side JSSE context from a PKCS#12 keystore (decision D10: development CA). */
public final class TlsContexts {
    /** Only modern protocol versions; TLS 1.3 preferred. */
    static final List<String> PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");

    private TlsContexts() {
    }

    public static SSLContext serverContext(Path keystore, char[] password, String type)
            throws IOException, GeneralSecurityException {
        if (!Files.isRegularFile(keystore)) {
            throw new IOException("TLS keystore not found: " + keystore
                    + " (run scripts/gen-dev-certs to create development certificates)");
        }
        KeyStore ks = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, password);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        Arrays.fill(password, '\0');
        return ctx;
    }

    /** Restricts a listening socket to {@link #PROTOCOLS}. */
    static void harden(SSLServerSocket socket) {
        List<String> enabled = new ArrayList<>();
        List<String> supported = Arrays.asList(socket.getSupportedProtocols());
        for (String p : PROTOCOLS) {
            if (supported.contains(p)) {
                enabled.add(p);
            }
        }
        socket.setEnabledProtocols(enabled.toArray(String[]::new));
        socket.setNeedClientAuth(false);
    }
}
