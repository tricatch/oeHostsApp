package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;
import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RewriteTest {

    @Test
    void aDraftWithoutBody_matchesTheRequest_andWaitsForAChange() {
        String draft = Rewrite.draft("GET", "API.example.com:443", "/v1/users?id=1", null);
        List<String> codes = RewriteRules.problems(draft).stream().map(p -> p.code()).toList();
        assertEquals(List.of(RewriteRules.P_RULE_NO_ACTION), codes, draft);
        assertTrue(draft.contains("host: 'api.example.com'"), draft);
        assertTrue(draft.contains("path: '/v1/users'"), draft);
        assertTrue(draft.contains("method: [GET]"), draft);
    }

    @Test
    void aDraftWithBody_keepsTheBodyExactly() {
        for (String body : List.of("{\"a\": 1}", "line 1\n  indented\n\nlast\n", "  leading spaces", "ends\n\n", "it's # not a comment: x")) {
            String draft = Rewrite.draft("POST", "a.com", "/x", body);
            RewriteRule r = RewriteRules.parse(draft).rules().get(0);
            assertEquals(body, r.responseBody().text(), draft);
            assertEquals("POST a.com/x", r.label());
        }
    }

    @Test
    void anOddPath_staysOneQuotedScalar() {
        String draft = Rewrite.draft("GET", "a.com", "/it's/#x: {y}", "ok");
        assertEquals(List.of("/it's/#x: {y}"), RewriteRules.parse(draft).rules().get(0).paths());
    }

    @Test
    void withRule_appendsAfterABlankLine() {
        assertEquals("R", Rewrite.withRule("  ", "R"));
        assertEquals("a\n\nR", Rewrite.withRule("a", "R"));
        assertEquals("a\n\nR", Rewrite.withRule("a\n", "R"));
        assertEquals("a\n\nR", Rewrite.withRule("a\n\n", "R"));
    }

    @Test
    void withEnabled_writesOrAddsTheKey() {
        String rules = """
                - name: one
                  match: { host: a.com }
                  response: { status: 200 }
                - match: { host: b.com }
                  enabled: false
                  response: { status: 200 }
                """;
        String off = Rewrite.withEnabled(rules, 0, false);
        assertTrue(off.startsWith("- enabled: false\n  name: one\n"), off);
        assertFalse(RewriteRules.parse(off).rules().get(0).enabled());
        assertEquals(rules, Rewrite.withEnabled(rules, 0, true), "true by default: nothing to write");
        String on = Rewrite.withEnabled(rules, 1, true);
        assertTrue(on.contains("  enabled: true\n"), on);
        assertTrue(RewriteRules.parse(on).rules().get(1).enabled());
    }

    @Test
    void withEnabled_refusesWhatItCannotWrite() {
        assertNull(Rewrite.withEnabled("- { match: { host: a.com }, response: { status: 200 } }", 0, false));
        assertNull(Rewrite.withEnabled("- match: {}", 0, false), "text with problems");
        assertNull(Rewrite.withEnabled("- { match: { host: a.com }, response: { status: 200 } }", 3, false));
    }

    @Test
    void serverName_dropsThePortAndTheDot() {
        assertEquals("a.com", Rewrite.serverName("A.com:8443"));
        assertEquals("a.com", Rewrite.serverName("a.com."));
        assertEquals("::1", Rewrite.serverName("[::1]:443"));
    }

    @Test
    void everyProblemAndNoteOfTheLibrary_hasAMessageInBothLanguages() throws Exception {
        for (String lang : List.of("en", "ko")) {
            Properties p = new Properties();
            try (InputStream in = RewriteTest.class.getResourceAsStream("/i18n/oehostsapp_" + lang + ".properties")) {
                p.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            }
            for (Field f : RewriteRules.class.getFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
                String prefix = f.getName().startsWith("P_") ? "app.rewrite.problem." : f.getName().startsWith("N_") ? "app.rewrite.note." : null;
                if (prefix == null) continue;
                String key = prefix + f.get(null);
                assertTrue(p.containsKey(key), lang + " lacks " + key);
            }
        }
    }
}
