package tricatch.oehostsapp.mcp;

import tricatch.oehostsapp.store.Settings;
import tricatch.oehostsapp.store.Store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** get_search and set_search, against a stand-in for the window that keeps the search as given. */
class McpSearchToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private Store store;
    private McpProtocol protocol;
    private Window window;

    /** Keeps what set_search gives, as the Network tab would show it. */
    private static final class Window implements AppControl {
        List<Settings.SearchCondition> conditions = new ArrayList<>();
        boolean all = true;
        String historyId;
        int calls;

        @Override
        public <T> T apply(List<Area> areas, Supplier<T> change) {
            return change.get();
        }

        @Override
        public List<String> chromeWords(boolean uddOnly) {
            return List.of();
        }

        @Override
        public void setCapturing(boolean on) {}

        @Override
        public void clearTraffic() {}

        @Override
        public Search search() {
            return new Search(all, List.copyOf(conditions), null, conditions.isEmpty() ? null : historyId,
                    conditions.isEmpty() ? -1 : 0, 3, false);
        }

        @Override
        public Search setSearch(List<Settings.SearchCondition> conditions, boolean all, String historyId) {
            calls++;
            this.conditions = new ArrayList<>(conditions);
            this.all = all;
            this.historyId = historyId == null ? "new" : historyId;
            return search();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        store = Store.open(dir.resolve("data.json"));
        store.data.settings.mcp.traffic = true;
        protocol = new McpProtocol(store);
        window = new Window();
        AppControl.set(window);
    }

    @AfterEach
    void tearDown() {
        AppControl.clear(window);
    }

    private JsonNode call(String tool, Object args) throws Exception {
        String a = args instanceof String s ? s : JSON.writeValueAsString(args);
        JsonNode r = protocol.handle(JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + a + "}}"));
        return r.get("result");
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
    void conditionsAreReadLineByLine() throws Exception {
        JsonNode s = ok("set_search", Map.of("conditions", "url api/*/users\n\nRES /\"error\":\\s*true/", "mode", "or"));
        assertEquals("or", s.path("mode").asText());
        assertEquals(2, s.path("conditions").size());
        assertEquals("res", s.path("conditions").get(1).path("where").asText(), "the place in lower case");
        assertEquals("/\"error\":\\s*true/", s.path("conditions").get(1).path("expression").asText());
        assertEquals(0, s.path("shown").asInt());
        assertFalse(window.all);

        JsonNode cleared = ok("set_search", Map.of("conditions", ""));
        assertTrue(cleared.path("conditions").isEmpty());
        assertTrue(cleared.path("shown").isNull(), "no condition: no count");
    }

    @Test
    void aConditionThatDoesNotReadChangesNothing() throws Exception {
        assertTrue(error("set_search", Map.of("conditions", "url ok\nbody x")).contains("Line 2"));
        assertTrue(error("set_search", Map.of("conditions", "req /(/")).contains("regular expression"));
        assertTrue(error("set_search", Map.of("conditions", "any **")).contains("matches everything"));
        assertTrue(error("set_search", Map.of("conditions", "url a", "mode", "xor")).contains("mode"));
        assertTrue(error("set_search", "{}").contains("conditions"));
        assertEquals(0, window.calls);
    }

    @Test
    void aSavedSearchIsUsedAgainByItsId() throws Exception {
        store.data.settings.monitor.searchHistory.add(new Settings.SearchSet("s1", false,
                List.of(new Settings.SearchCondition("req", "token"))));
        store.data.settings.monitor.searchConditionHistory.add(new Settings.SearchCondition("url", "api"));
        JsonNode got = ok("get_search", "{}");
        assertEquals("s1", got.path("searches").get(0).path("id").asText());
        assertEquals("or", got.path("searches").get(0).path("mode").asText());
        assertEquals("api", got.path("recentConditions").get(0).path("expression").asText());

        JsonNode s = ok("set_search", Map.of("historyId", "s1"));
        assertEquals("s1", s.path("historyId").asText());
        assertEquals("token", s.path("conditions").get(0).path("expression").asText());
        assertEquals("or", s.path("mode").asText());

        assertTrue(error("set_search", Map.of("historyId", "nope")).contains("get_search"));
        assertTrue(error("set_search", Map.of("historyId", "s1", "mode", "and")).contains("alone"));
    }

    @Test
    void offeredOnlyWithTheTraffic() throws Exception {
        store.data.settings.mcp.traffic = false;
        assertTrue(error("get_search", "{}").contains("not offered"));
        assertTrue(error("set_search", Map.of("conditions", "url a")).contains("not offered"));
        assertEquals(0, window.calls);
    }
}
