package tricatch.oehostsapp.mcp;

import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oehostsapp.store.Store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** The Rewrite tools, run without a window (straight on the store). */
class McpRewriteToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RULES = """
            - name: users mock
              match:
                host: api.example.test
                path: /v1/users
              response:
                mock: true
                body:
                  text: '[]'
            - name: no csp
              match: { host: '*.example.test' }
              response: { header: [ "--Content-Security-Policy" ] }
            """;

    @TempDir
    Path dir;

    private Store store;
    private McpProtocol protocol;
    private Supplier<Traffic.Snapshot> source;

    @BeforeEach
    void setUp() throws Exception {
        assertNull(AppControl.current(), "no window in tests");
        store = Store.open(dir.resolve("data.json"));
        protocol = new McpProtocol(store);
    }

    @AfterEach
    void tearDown() {
        if (source != null) Traffic.clearSource(source);
        ReverseProxyServer.setRewriteRules(null);
    }

    private JsonNode call(String tool, Object args) throws Exception {
        String a = args instanceof String s ? s : JSON.writeValueAsString(args);
        return protocol.handle(JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + a + "}}")).get("result");
    }

    private JsonNode ok(String tool, Object args) throws Exception {
        JsonNode r = call(tool, args);
        assertFalse(r.path("isError").asBoolean(), () -> tool + ": " + r.path("content").get(0).path("text").asText());
        return r.path("structuredContent");
    }

    private String error(String tool, Object args) throws Exception {
        JsonNode r = call(tool, args);
        assertTrue(r.path("isError").asBoolean(), tool + " should fail");
        return r.path("content").get(0).path("text").asText();
    }

    @Test
    void theToolsAreListed_withTheSyntax() throws Exception {
        JsonNode list = protocol.handle(JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        List<String> names = new java.util.ArrayList<>();
        list.path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertTrue(names.containsAll(List.of("get_rewrite", "set_rewrite", "add_rewrite_rule", "set_rewrite_rule_enabled", "delete_rewrite_rule", "draft_rewrite_rule")), names.toString());
        list.path("result").path("tools").forEach(t -> {
            if (t.path("name").asText().equals("set_rewrite")) assertTrue(t.path("description").asText().contains("mock: true"));
        });
    }

    @Test
    void rulesAreSetCheckedAndPutInForce() throws Exception {
        JsonNode r = ok("get_rewrite", "{}");
        assertFalse(r.path("enabled").asBoolean());
        assertEquals(0, r.path("list").size());

        // Rules with problems are refused, with the app's own messages, and nothing changes.
        String why = error("set_rewrite", Map.of("rules", "- match: { host: a.test }\n  response: { status: 99 }\n"));
        assertTrue(why.contains("line 2:"), why);
        assertTrue(why.contains("200"), why);
        assertEquals("", store.data.settings.rewrite.rules);

        r = ok("set_rewrite", Map.of("rules", RULES.replace("\n", "\r\n"), "enabled", true));
        assertEquals(RULES, store.data.settings.rewrite.rules, "line ends as the editor keeps them");
        assertTrue(store.data.settings.rewrite.enabled);
        assertTrue(r.path("inForce").asBoolean());
        assertEquals(2, r.path("list").size());
        JsonNode first = r.path("list").get(0);
        assertEquals("users mock", first.path("name").asText());
        assertEquals(1, first.path("line").asInt());
        assertTrue(first.path("mock").asBoolean());
        assertEquals("/v1/users", first.path("paths").get(0).asText());
        // No vhost, no SSL proxy: the host does not reach the reverse proxy, and the result says so.
        assertFalse(first.path("reachesReverseProxy").asBoolean());
        assertTrue(r.has("note"));
        assertEquals(2, ReverseProxyServer.getRewriteRules().rules().size(), "in force at once");

        ok("set_rewrite", Map.of("enabled", false));
        assertTrue(ReverseProxyServer.getRewriteRules().isEmpty());
        assertEquals(RULES, store.data.settings.rewrite.rules, "the switch alone leaves the rules");
        assertTrue(error("set_rewrite", "{}").contains("enabled"));
    }

    @Test
    void aRuleIsAdded_andSwitched() throws Exception {
        ok("set_rewrite", Map.of("rules", RULES));
        JsonNode r = ok("add_rewrite_rule", Map.of("rule", "- name: debug\n  match: { host: dev.example.test }\n  request:\n    header: [ \"X-Debug: 1\" ]"));
        assertEquals(3, r.path("list").size());
        assertEquals("debug", r.path("list").get(2).path("name").asText());
        assertTrue(store.data.settings.rewrite.rules.startsWith(RULES));

        assertTrue(error("add_rewrite_rule", Map.of("rule", "name: x")).contains("list item"));
        assertTrue(error("add_rewrite_rule", Map.of("rule", "- match: { host: a.test }")).contains("line"));
        assertTrue(error("add_rewrite_rule", Map.of("rule", "- { match: { host: a.test }, response: { status: 201 } }\n- { match: { host: b.test }, response: { status: 201 } }"))
                .contains("exactly one"));
        assertEquals(3, ok("get_rewrite", "{}").path("list").size());

        r = ok("set_rewrite_rule_enabled", Map.of("index", 0, "enabled", false));
        assertFalse(r.path("list").get(0).path("enabled").asBoolean());
        assertTrue(store.data.settings.rewrite.rules.contains("enabled: false"));
        r = ok("set_rewrite_rule_enabled", Map.of("index", 0, "enabled", true));
        assertTrue(r.path("list").get(0).path("enabled").asBoolean());

        // A rule whose values are in flow style is still a block: its switch is written.
        assertFalse(ok("set_rewrite_rule_enabled", Map.of("index", 1, "enabled", false)).path("list").get(1).path("enabled").asBoolean());
        // A rule that is one flow mapping cannot take a line.
        ok("add_rewrite_rule", Map.of("rule", "- { name: flow, match: { host: c.test }, response: { status: 201 } }"));
        assertTrue(error("set_rewrite_rule_enabled", Map.of("index", 3, "enabled", false)).contains("flow style"));
        assertTrue(error("set_rewrite_rule_enabled", Map.of("index", 7, "enabled", false)).contains("index 7"));
    }

    @Test
    void trafficShowsWhatRewriteDid_andDraftsARule() throws Exception {
        store.data.settings.mcp.traffic = true;
        long t = 1_700_000_000_000L;
        Traffic.Entry mocked = new Traffic.Entry("r1", true, false, false, t, t + 2, t + 3,
                "GET", "api.example.test", "/v1/users?page=2", "https://api.example.test/v1/users?page=2", null, 200, null,
                List.of("GET /v1/users?page=2 HTTP/1.1", "Host: api.example.test", "Cookie: SID=secret-sid"),
                List.of("HTTP/1.1 200 OK", "Content-Type: application/json", "Content-Length: 40"),
                null, "{\"users\":[\"kim\"],\"token\":\"tok-123\"}".getBytes(StandardCharsets.UTF_8),
                false, false, false, 0, 0, List.of(),
                new Traffic.Rewritten(List.of("users mock"), null, true, null, null));
        Traffic.Entry edited = new Traffic.Entry("r2", true, false, false, t, t + 9, t + 10,
                "GET", "app.example.test", "/", "https://app.example.test/", null, 200, null,
                List.of("GET / HTTP/1.1", "Host: app.example.test"),
                List.of("HTTP/1.1 200 OK", "Content-Length: 2"),
                null, "ok".getBytes(StandardCharsets.UTF_8), false, false, false, 0, 0, List.of(),
                new Traffic.Rewritten(List.of("no csp"), "body.binary", false, null,
                        List.of("HTTP/1.1 200 OK", "Content-Security-Policy: default-src 'none'", "Set-Cookie: SID=secret-sid")));
        Traffic.Entry forward = new Traffic.Entry("f3", false, false, false, t, t + 1, t + 2,
                "GET", "plain.example.test", "/", "http://plain.example.test/", "127.0.0.1", 200, null,
                List.of("GET http://plain.example.test/ HTTP/1.1"), List.of("HTTP/1.1 200 OK"), null, null,
                false, false, false, 10, 10, List.of());
        source = () -> new Traffic.Snapshot(true, List.of(mocked, edited, forward));
        Traffic.setSource(source);

        JsonNode list = ok("list_traffic", "{}").path("entries");
        JsonNode r1 = null;
        for (JsonNode e : list) if (e.path("id").asText().equals("r1")) r1 = e;
        assertNotNull(r1);
        assertEquals("users mock", r1.path("rewriteRules").get(0).asText());
        assertTrue(r1.path("mocked").asBoolean());

        JsonNode one = ok("get_traffic", "{\"id\":\"r2\"}");
        JsonNode rw = one.path("rewrite");
        assertEquals("no csp", rw.path("rules").get(0).asText());
        assertFalse(rw.path("mocked").asBoolean());
        assertTrue(rw.path("note").asText().contains("not text"), rw.toString());
        String received = rw.path("receivedResponseHeaders").toString();
        assertTrue(received.contains("Content-Security-Policy"));
        assertFalse(received.contains("secret-sid"), "received headers are redacted too");
        assertFalse(rw.has("receivedRequestHeaders"));

        // The draft matches the request without its query; its body passes the redactor.
        JsonNode draft = ok("draft_rewrite_rule", Map.of("id", "r1", "responseBody", true));
        String rule = draft.path("rule").asText();
        assertTrue(rule.contains("host: 'api.example.test'"), rule);
        assertTrue(rule.contains("path: '/v1/users'"), rule);
        assertTrue(rule.contains("kim"), rule);
        assertFalse(rule.contains("tok-123"), rule);
        assertEquals(0, draft.path("problems").size(), draft.toString());
        assertEquals(1, ok("draft_rewrite_rule", Map.of("id", "r1")).path("problems").size(), "the commented draft changes nothing yet");
        assertTrue(error("draft_rewrite_rule", Map.of("id", "f3")).contains("reverse proxy"));
        assertTrue(error("draft_rewrite_rule", Map.of("id", "nope")).contains("list_traffic"));
    }

    @Test
    void aRuleIsDeleted_andTheOthersStayAsWritten() throws Exception {
        ok("set_rewrite", Map.of("rules", RULES, "enabled", true));
        JsonNode r = ok("delete_rewrite_rule", Map.of("index", 0));
        assertEquals(1, r.path("list").size());
        assertEquals("no csp", r.path("list").get(0).path("name").asText());
        assertEquals(RULES.substring(RULES.indexOf("- name: no csp")), store.data.settings.rewrite.rules);
        assertEquals(1, ReverseProxyServer.getRewriteRules().rules().size(), "in force at once");

        assertTrue(error("delete_rewrite_rule", Map.of("index", 3)).contains("index 3"));
        r = ok("delete_rewrite_rule", Map.of("index", 0));
        assertEquals(0, r.path("list").size());
        assertEquals("", store.data.settings.rewrite.rules);

        ok("set_rewrite", Map.of("rules", "[ { match: { host: a.test }, response: { status: 201 } } ]\n"));
        assertTrue(error("delete_rewrite_rule", Map.of("index", 0)).contains("flow-style"));
    }

    @Test
    void draftsFromTheRequestBody_andMocksTheWholeResponse() throws Exception {
        store.data.settings.mcp.traffic = true;
        long t = 1_700_000_000_000L;
        Traffic.Entry login = new Traffic.Entry("p1", true, false, false, t, t + 2, t + 3,
                "POST", "api.example.test:443", "/v1/login?x=1", "https://api.example.test/v1/login?x=1", null, 401, null,
                List.of("POST /v1/login?x=1 HTTP/1.1", "Host: api.example.test", "Content-Type: application/json"),
                List.of("HTTP/1.1 401 Unauthorized", "Content-Type: application/json; charset=utf-8", "Set-Cookie: SID=secret-sid"),
                "{\"id\":\"kim\",\"password\":\"pw-secret\"}".getBytes(StandardCharsets.UTF_8),
                "{\"error\":\"login required\"}".getBytes(StandardCharsets.UTF_8),
                false, false, false, 0, 0, List.of());
        Traffic.Entry deleted = new Traffic.Entry("p2", true, false, false, t, t + 2, t + 3,
                "DELETE", "api.example.test", "/v1/users/2", "https://api.example.test/v1/users/2", null, 204, null,
                List.of("DELETE /v1/users/2 HTTP/1.1"), List.of("HTTP/1.1 204 No Content"), null, null,
                false, false, false, 0, 0, List.of());
        Traffic.Entry image = new Traffic.Entry("p3", true, false, false, t, t + 2, t + 3,
                "GET", "api.example.test", "/logo.png", "https://api.example.test/logo.png", null, 200, null,
                List.of("GET /logo.png HTTP/1.1"), List.of("HTTP/1.1 200 OK", "Content-Type: image/png"), null,
                new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1, 2, (byte) 0xff}, false, false, false, 0, 0, List.of());
        source = () -> new Traffic.Snapshot(true, List.of(login, deleted, image));
        Traffic.setSource(source);

        JsonNode draft = ok("draft_rewrite_rule", Map.of("id", "p1", "requestBody", true));
        String rule = draft.path("rule").asText();
        assertEquals(0, draft.path("problems").size(), draft.toString());
        assertTrue(rule.contains("name: 'POST api.example.test/v1/login'"), rule);
        assertTrue(rule.contains("path: '/v1/login'"), rule);
        assertTrue(rule.contains("request:"), rule);
        assertTrue(rule.contains("kim"), rule);
        assertFalse(rule.contains("pw-secret"), "the request body passes the redactor: " + rule);

        draft = ok("draft_rewrite_rule", Map.of("id", "p1", "mock", true));
        rule = draft.path("rule").asText();
        assertEquals(0, draft.path("problems").size(), draft.toString());
        assertTrue(rule.contains("mock: true"), rule);
        assertTrue(rule.contains("status: 401"), rule);
        assertTrue(rule.contains("Content-Type: application/json; charset=utf-8"), rule);
        assertTrue(rule.contains("login required"), rule);
        assertFalse(rule.contains("secret-sid"), "only Content-Type is taken: " + rule);

        // A response without a body mocks with its status alone.
        draft = ok("draft_rewrite_rule", Map.of("id", "p2", "mock", true));
        assertEquals(0, draft.path("problems").size(), draft.toString());
        assertTrue(draft.path("rule").asText().contains("status: 204"), draft.toString());
        assertFalse(draft.path("rule").asText().contains("body:"), draft.toString());

        assertTrue(error("draft_rewrite_rule", Map.of("id", "p2", "requestBody", true)).contains("no body"));
        assertTrue(error("draft_rewrite_rule", Map.of("id", "p3", "mock", true)).contains("not text"));
        assertTrue(error("draft_rewrite_rule", Map.of("id", "p1", "mock", true, "requestBody", true)).contains("at most one"));
    }
}
