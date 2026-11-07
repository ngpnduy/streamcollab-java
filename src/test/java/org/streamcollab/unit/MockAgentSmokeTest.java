package org.streamcollab.unit;

import org.streamcollab.dev.MockAgent;
import org.streamcollab.client.httpbridge.MiniJson;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/** Socket-level checks of the runnable development fixture, never real server evidence. */
public final class MockAgentSmokeTest {
    private static int checks;
    private static void check(boolean condition, String description) {
        checks++;
        if (!condition) throw new AssertionError(description);
    }
    private static HttpResponse<String> request(HttpClient client, MockAgent agent,
                                               String path, String json) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + agent.port() + path))
                .timeout(Duration.ofSeconds(6)).header("X-Agent-Token", agent.tokenForTrustedLauncher());
        if (json != null) builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        else builder.GET();
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
    private static Map<String,Object> data(HttpResponse<String> response) {
        return MiniJson.obj(MiniJson.object(response.body()).get("data"));
    }
    public static void main(String[] args) throws Exception {
        try (MockAgent agent = new MockAgent(0);
             HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var uiPage = request(client, agent, "/", null);
            check(uiPage.statusCode() == 200 && uiPage.body().contains("js/api.js"), "packaged UI served");
            check(uiPage.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"), "UI CSP preserved");
            check(request(client, agent, "/js/api.js", null).statusCode() == 200, "HTTP adapter asset served");
            var initial = request(client, agent, "/api/state", null);
            check(initial.statusCode() == 200, "snapshot available");
            check(data(initial).get("connection_state").equals("DISCONNECTED"), "starts disconnected");
            check(data(initial).get("current_user_id") == null, "no invented user before login");
            String cursor = (String)data(initial).get("cursor");
            var login = request(client, agent, "/api/login",
                    "{\"server_host\":\"unused.invalid\",\"server_tcp_port\":9000,\"username\":\"demo\",\"password\":\"fixture-secret\"}");
            check(login.statusCode() == 202 && data(login).get("connection_state").equals("ONLINE"), "mock login");
            var events = request(client, agent, "/api/events?after=" + cursor, null);
            check(events.body().contains("AUTHENTICATING") && events.body().contains("MOCK_ONLY"), "mock transitions exposed");
            cursor = (String)data(events).get("next_cursor");
            String command = "{\"request_id\":\"r1\",\"target\":{\"kind\":\"DIRECT\",\"user_id\":\"peer\"},\"text\":\"hello\"}";
            var send = request(client, agent, "/api/messages", command);
            check(send.statusCode() == 202, "send admitted");
            check(request(client, agent, "/api/messages", command).body().equals(send.body()), "retry preserves message ID");
            boolean delivered = false;
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!delivered && System.nanoTime() < deadline) {
                var page = request(client, agent, "/api/events?after=" + cursor, null);
                check(page.statusCode() == 200, "poll successful");
                delivered = page.body().contains("DELIVERED_TO_RECIPIENT");
                cursor = (String)data(page).get("next_cursor");
            }
            check(delivered, "scheduled mock receipt arrives via HTTP");
            var snapshot = request(client, agent, "/api/state", null);
            check(snapshot.body().contains("DELIVERED_TO_RECIPIENT"), "receipt reconciles into snapshot");
            check(!snapshot.body().contains("fixture-secret") && !snapshot.body().contains(agent.tokenForTrustedLauncher()), "no secrets in snapshot");
            var file = request(client, agent, "/api/uploads", "{}");
            check(file.statusCode() == 501 && file.body().contains("FILE_SERVICE_NOT_READY"), "file service remains explicitly unavailable");
            check(request(client, agent, "/api/events?after=expired", null).statusCode() == 409, "resync required");
            check(request(client, agent, "/api/logout", "{}").statusCode() == 200, "logout");
            check(request(client, agent, "/api/messages", command.replace("r1", "r2")).statusCode() == 401, "offline sends denied");
        }
        System.out.println("PASS: " + checks + " development mock checks (no real network service)");
    }
}
