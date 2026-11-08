package org.streamcollab.server.app;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.streamcollab.server.auth.Authenticator;
import org.streamcollab.server.routing.ChatRouter;
import org.streamcollab.server.routing.FileRelay;
import org.streamcollab.server.sessions.SessionManager;
import org.streamcollab.shared.protocol.ProtocolLimits;

/**
 * Server configuration: every name, default and bound in one place (Member 2 owns names and
 * defaults; task_assignment.md section 6). No setting defaults to an unbounded resource.
 *
 * <p>File and payload limits are validated against the shared {@link ProtocolLimits} (Member 1), so
 * the server never accepts something the shared codec would reject.
 *
 * <p>Unknown keys are rejected so typos fail at startup instead of silently using a default.
 * The keystore password may come from the environment variable
 * {@code STREAMCOLLAB_KEYSTORE_PASSWORD}, which takes precedence over the file.
 */
public final class ServerConfig {
    public static final String KEYSTORE_PASSWORD_ENV = "STREAMCOLLAB_KEYSTORE_PASSWORD";

    /** Key -> default value. Iteration order is the documented order. */
    static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    static {
        // Network
        DEFAULTS.put("server_bind_address", "0.0.0.0");
        DEFAULTS.put("server_tcp_port", "9000");
        DEFAULTS.put("server_udp_port", "9001");
        DEFAULTS.put("max_udp_payload_bytes", "1200");
        // TLS / accounts / transport integration
        DEFAULTS.put("tls_keystore_path", "config/certs/server-keystore.p12");
        DEFAULTS.put("tls_keystore_password", "");
        DEFAULTS.put("tls_keystore_type", "PKCS12");
        DEFAULTS.put("accounts_path", "config/accounts.properties");
        DEFAULTS.put("transport_adapter_class", "");
        // Sessions
        DEFAULTS.put("heartbeat_interval_ms", "2000");
        DEFAULTS.put("session_timeout_ms", "10000");
        DEFAULTS.put("udp_bind_timeout_ms", "10000");
        DEFAULTS.put("max_sessions", "64");
        // Control channel
        DEFAULTS.put("max_control_connections", "64");
        DEFAULTS.put("control_max_frame_bytes", "65536");
        DEFAULTS.put("control_handshake_timeout_ms", "10000");
        DEFAULTS.put("control_idle_timeout_ms", "30000");
        // Authentication
        DEFAULTS.put("auth_max_failures", "5");
        DEFAULTS.put("auth_failure_window_ms", "60000");
        DEFAULTS.put("auth_max_concurrent", "4");
        // Chat
        DEFAULTS.put("chat_max_text_bytes", "4000");
        DEFAULTS.put("chat_receipt_timeout_ms", "15000");
        DEFAULTS.put("chat_max_pending_direct_per_session", "256");
        DEFAULTS.put("chat_dedup_window", "512");
        // Queues
        DEFAULTS.put("outbound_window_per_session", "16");
        DEFAULTS.put("outbound_queue_per_session", "1024");
        DEFAULTS.put("inbound_lane_capacity", "256");
        DEFAULTS.put("inbound_max_lanes_per_session", "16");
        // File relay
        DEFAULTS.put("file_max_size_bytes", String.valueOf(ProtocolLimits.MAX_FILE_SIZE_BYTES));
        DEFAULTS.put("file_max_chunk_bytes", String.valueOf(ProtocolLimits.MAX_FILE_CHUNK_SIZE));
        DEFAULTS.put("file_max_filename_bytes", "255");
        DEFAULTS.put("file_max_active_per_user", "4");
        DEFAULTS.put("file_max_active_total", "64");
        DEFAULTS.put("file_relay_window_bytes", "524288");
        DEFAULTS.put("file_relay_window_max_chunks", "8");
        DEFAULTS.put("file_relay_admission_timeout_ms", "30000");
        DEFAULTS.put("file_offer_timeout_ms", "120000");
        DEFAULTS.put("file_idle_timeout_ms", "60000");
        DEFAULTS.put("file_tombstone_ms", "60000");
        DEFAULTS.put("file_max_tombstones", "256");
        // Presence / maintenance
        DEFAULTS.put("presence_coalesce_ms", "100");
        DEFAULTS.put("presence_refresh_ms", "15000");
        DEFAULTS.put("maintenance_interval_ms", "500");
    }

    private final Map<String, String> values;

    private ServerConfig(Map<String, String> values) {
        this.values = values;
        validate();
    }

    public static ServerConfig defaults() {
        return from(new Properties());
    }

    public static ServerConfig load(Path path) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return from(p);
    }

    public static ServerConfig from(Properties p) {
        Map<String, String> v = new LinkedHashMap<>(DEFAULTS);
        for (String key : p.stringPropertyNames()) {
            if (!DEFAULTS.containsKey(key)) {
                throw new IllegalArgumentException("unknown server setting: " + key);
            }
            v.put(key, p.getProperty(key).trim());
        }
        return new ServerConfig(v);
    }

    /** Returns a copy with one setting changed (tests). */
    public ServerConfig with(String key, Object value) {
        if (!DEFAULTS.containsKey(key)) {
            throw new IllegalArgumentException("unknown server setting: " + key);
        }
        Map<String, String> v = new LinkedHashMap<>(values);
        v.put(key, String.valueOf(value));
        return new ServerConfig(v);
    }

    private void validate() {
        port("server_tcp_port");
        port("server_udp_port");
        range("max_udp_payload_bytes", 256, ProtocolLimits.MAX_UDP_PAYLOAD_BYTES);
        range("heartbeat_interval_ms", 100, 60_000);
        range("session_timeout_ms", 300, 600_000);
        if (longValue("session_timeout_ms") < 2 * longValue("heartbeat_interval_ms")) {
            throw new IllegalArgumentException("session_timeout_ms must be at least 2 x heartbeat_interval_ms");
        }
        range("udp_bind_timeout_ms", 100, 600_000);
        range("max_sessions", 1, 10_000);
        range("max_control_connections", 1, 10_000);
        range("control_max_frame_bytes", 1024, ProtocolLimits.MAX_APP_MESSAGE_BYTES);
        range("control_handshake_timeout_ms", 100, 120_000);
        range("control_idle_timeout_ms", 100, 3_600_000);
        range("auth_max_failures", 1, 1000);
        range("auth_failure_window_ms", 1, 86_400_000);
        range("auth_max_concurrent", 1, 256);
        range("chat_max_text_bytes", 1, 60_000);
        range("chat_receipt_timeout_ms", 100, 600_000);
        range("chat_max_pending_direct_per_session", 1, 100_000);
        range("chat_dedup_window", 1, 100_000);
        range("outbound_window_per_session", 1, 100_000);
        range("outbound_queue_per_session", 0, 1_000_000);
        range("inbound_lane_capacity", 1, 100_000);
        range("inbound_max_lanes_per_session", 2, 1024);
        range("file_max_size_bytes", 0, ProtocolLimits.MAX_FILE_SIZE_BYTES);
        range("file_max_chunk_bytes", 1, ProtocolLimits.MAX_FILE_CHUNK_SIZE);
        range("file_max_filename_bytes", 1, ProtocolLimits.MAX_FILENAME_LENGTH);
        range("file_max_active_per_user", 1, ProtocolLimits.MAX_ACTIVE_TRANSFERS);
        range("file_max_active_total", 1, 100_000);
        range("file_relay_window_bytes", 1024, 64L << 20);
        range("file_relay_window_max_chunks", 1, 4096);
        range("file_relay_admission_timeout_ms", 1, 600_000);
        range("file_offer_timeout_ms", 1, 3_600_000);
        range("file_idle_timeout_ms", 1, 3_600_000);
        range("file_tombstone_ms", 0, 3_600_000);
        range("file_max_tombstones", 0, 100_000);
        range("presence_coalesce_ms", 0, 10_000);
        range("presence_refresh_ms", 100, 3_600_000);
        range("maintenance_interval_ms", 10, 60_000);
    }

    private void port(String key) {
        range(key, 0, 65_535);
    }

    private void range(String key, long min, long max) {
        long v = longValue(key);
        if (v < min || v > max) {
            throw new IllegalArgumentException(key + "=" + v + " outside [" + min + ", " + max + "]");
        }
    }

    // --------------------------------------------------------------------- accessors

    public String string(String key) {
        String v = values.get(key);
        if (v == null) {
            throw new IllegalArgumentException("unknown server setting: " + key);
        }
        return v;
    }

    public long longValue(String key) {
        try {
            return Long.parseLong(string(key));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be an integer");
        }
    }

    public int intValue(String key) {
        return Math.toIntExact(longValue(key));
    }

    public Path path(String key) {
        return Path.of(string(key));
    }

    public String bindAddress() {
        return string("server_bind_address");
    }

    public int tcpPort() {
        return intValue("server_tcp_port");
    }

    public int udpPort() {
        return intValue("server_udp_port");
    }

    public char[] keystorePassword() {
        String env = System.getenv(KEYSTORE_PASSWORD_ENV);
        String v = env != null && !env.isEmpty() ? env : string("tls_keystore_password");
        return v.toCharArray();
    }

    public SessionManager.Limits sessionLimits() {
        return new SessionManager.Limits(intValue("max_sessions"), longValue("session_timeout_ms"),
                longValue("udp_bind_timeout_ms"));
    }

    public Authenticator.Limits authLimits() {
        return new Authenticator.Limits(intValue("auth_max_failures"), longValue("auth_failure_window_ms"),
                intValue("auth_max_concurrent"));
    }

    public ChatRouter.Limits chatLimits() {
        return new ChatRouter.Limits(intValue("chat_max_text_bytes"), longValue("chat_receipt_timeout_ms"),
                intValue("chat_max_pending_direct_per_session"), intValue("chat_dedup_window"));
    }

    public FileRelay.Limits fileLimits() {
        return new FileRelay.Limits(longValue("file_max_size_bytes"), intValue("file_max_chunk_bytes"),
                intValue("file_max_filename_bytes"), intValue("file_max_active_per_user"),
                intValue("file_max_active_total"), longValue("file_relay_window_bytes"), intValue("file_relay_window_max_chunks"),
                longValue("file_relay_admission_timeout_ms"), longValue("file_offer_timeout_ms"),
                longValue("file_idle_timeout_ms"), longValue("file_tombstone_ms"), intValue("file_max_tombstones"));
    }

    /** Effective settings with secrets redacted, for the startup log. */
    public Map<String, String> redacted() {
        Map<String, String> m = new LinkedHashMap<>(values);
        m.put("tls_keystore_password", values.get("tls_keystore_password").isEmpty() ? "" : "******");
        return m;
    }
}
