package org.streamcollab.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Creates a throw-away self-signed server certificate (SAN localhost/127.0.0.1) and a matching
 * client truststore with the JDK's {@code keytool}. Test use only; development certificates for
 * the demo come from {@code scripts/gen-dev-certs}.
 */
final class ServerTestPki {
    static final String KEYSTORE_PASSWORD = "test-keystore-pw";
    static final String TRUSTSTORE_PASSWORD = "changeit";

    final Path keystore;
    final Path truststore;

    private ServerTestPki(Path keystore, Path truststore) {
        this.keystore = keystore;
        this.truststore = truststore;
    }

    static ServerTestPki create(Path dir) throws IOException, InterruptedException {
        Path ks = dir.resolve("server.p12");
        Path crt = dir.resolve("server.crt");
        Path ts = dir.resolve("trust.p12");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-keystore", ks.toString(), "-storetype", "PKCS12",
                "-storepass", KEYSTORE_PASSWORD, "-keypass", KEYSTORE_PASSWORD);
        keytool("-exportcert", "-alias", "server", "-keystore", ks.toString(), "-storepass", KEYSTORE_PASSWORD,
                "-file", crt.toString());
        keytool("-importcert", "-noprompt", "-alias", "server", "-file", crt.toString(), "-keystore", ts.toString(),
                "-storetype", "PKCS12", "-storepass", TRUSTSTORE_PASSWORD);
        return new ServerTestPki(ks, ts);
    }

    private static void keytool(String... args) throws IOException, InterruptedException {
        String exe = System.getProperty("os.name").toLowerCase().contains("win") ? "keytool.exe" : "keytool";
        Path tool = Path.of(System.getProperty("java.home"), "bin", exe);
        List<String> cmd = new ArrayList<>();
        cmd.add(Files.exists(tool) ? tool.toString() : "keytool");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] output = p.getInputStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IOException("keytool failed: " + String.join(" ", args) + "\n" + new String(output));
        }
    }
}
