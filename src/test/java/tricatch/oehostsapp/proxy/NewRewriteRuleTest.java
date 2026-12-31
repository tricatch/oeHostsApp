package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;
import tricatch.oe.proxy.rewrite.QueryOp;
import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;
import tricatch.oehostsapp.proxy.NewRewriteRule.Action;
import tricatch.oehostsapp.proxy.NewRewriteRule.Body;
import tricatch.oehostsapp.proxy.NewRewriteRule.Header;
import tricatch.oehostsapp.proxy.NewRewriteRule.Replace;
import tricatch.oehostsapp.proxy.NewRewriteRule.Side;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NewRewriteRuleTest {

    private static NewRewriteRule rule(Action action, Side side, List<Header> headers, String status, Body body) {
        return new NewRewriteRule("", "API.example.com:443", "/v1/users?id=1", false, "get", action, side, headers, status, body);
    }

    private static RewriteRule parsed(NewRewriteRule r) {
        String yaml = r.yaml();
        assertEquals(List.of(), RewriteRules.problems(yaml), yaml);
        return RewriteRules.parse(yaml).rules().get(0);
    }

    private static List<String> codes(NewRewriteRule r) {
        return RewriteRules.problems(r.yaml()).stream().map(p -> p.code()).toList();
    }

    @Test
    void match_takesTheHostWithoutPort_thePathWithoutQuery_andTheMethod() {
        RewriteRule p = parsed(rule(Action.STATUS, null, null, "503", null));
        assertEquals("api.example.com", p.host());
        assertEquals(List.of("/v1/users"), p.paths());
        assertEquals(Set.of("GET"), p.methods());
        assertEquals("GET api.example.com/v1/users", p.label());
        assertEquals(503, p.status());
    }

    @Test
    void below_addsTheAntWildcard_andBlankMeansEverything() {
        assertEquals("/v1/users/**", new NewRewriteRule("", "a.com", "/v1/users", true, "", Action.STATUS, null, null, "200", null).pathPattern());
        assertEquals("/**", new NewRewriteRule("", "a.com", "/", true, "", Action.STATUS, null, null, "200", null).pathPattern());
        // "This path and everything below": the path itself matches too.
        RewriteRule below = parsed(new NewRewriteRule("", "a.com", "/v1/users", true, "", Action.STATUS, null, null, "200", null));
        assertTrue(below.matches("a.com", "GET", "/v1/users"));
        assertTrue(below.matches("a.com", "GET", "/v1/users/7/posts"));
        assertFalse(below.matches("a.com", "GET", "/v1/usersX"));
        RewriteRule exact = parsed(new NewRewriteRule("", "a.com", "/v1/users", false, "", Action.STATUS, null, null, "200", null));
        assertFalse(exact.matches("a.com", "GET", "/v1/users/7"));
        NewRewriteRule any = new NewRewriteRule("my rule", "*.a.com", " ", false, " ", Action.STATUS, null, null, "200", null);
        assertNull(any.pathPattern());
        RewriteRule p = parsed(any);
        assertEquals("*.a.com", p.host());
        assertEquals(List.of("/**"), p.paths());
        assertTrue(p.methods().isEmpty());
        assertEquals("my rule", p.label());
    }

    @Test
    void responseBody_wholeText_isKeptExactly() {
        for (String text : List.of("{\"a\": 1}", "line 1\n  indented\n\nlast\n", "it's # not a comment: x", "")) {
            RewriteRule p = parsed(rule(Action.RESPONSE_BODY, null, null, null, Body.text(text)));
            assertEquals(text, p.responseBody().text());
            assertFalse(p.mock());
        }
    }

    @Test
    void requestBody_replace_keepsOrderAndRegex() {
        RewriteRule p = parsed(rule(Action.REQUEST_BODY, null, null, null, Body.replace(List.of(
                new Replace("\"admin\":false", "\"admin\":true", false), new Replace("id=(\\d+)", "id=$1-test", true)))));
        assertEquals(List.of(new RewriteRule.Replace("\"admin\":false", "\"admin\":true", false),
                new RewriteRule.Replace("id=(\\d+)", "id=$1-test", true)), p.requestBody().replace());
        assertNull(p.responseBody());
    }

    @Test
    void file_isAnAbsolutePath() {
        String abs = java.nio.file.Path.of("x.json").toAbsolutePath().toString();
        assertEquals(abs, parsed(rule(Action.RESPONSE_BODY, null, null, null, Body.file(" " + abs + " "))).responseBody().file());
        assertEquals(List.of(RewriteRules.P_FILE_ABSOLUTE), codes(rule(Action.RESPONSE_BODY, null, null, null, Body.file("x.json"))));
    }

    @Test
    void headers_setAndRemove_onTheChosenSide() {
        List<Header> hs = List.of(new Header("X-Debug", "1"), new Header("Cookie", null));
        RewriteRule req = parsed(rule(Action.HEADER, Side.REQUEST, hs, null, null));
        assertEquals(2, req.requestHeaders().size());
        assertTrue(req.requestHeaders().get(1).removes());
        assertTrue(req.responseHeaders().isEmpty());
        RewriteRule res = parsed(rule(Action.HEADER, Side.RESPONSE, hs, null, null));
        assertEquals("X-Debug", res.responseHeaders().get(0).name());
        assertEquals("1", res.responseHeaders().get(0).value());
    }

    @Test
    void mock_withStatusHeadersAndBody_orNothingButMock() {
        RewriteRule p = parsed(rule(Action.MOCK, null, List.of(new Header("Content-Type", "application/json")), "201", Body.text("{}")));
        assertTrue(p.mock());
        assertEquals(201, p.status());
        assertEquals("{}", p.responseBody().text());
        RewriteRule bare = parsed(rule(Action.MOCK, null, List.of(), " ", null));
        assertTrue(bare.mock());
        assertNull(bare.status());
    }

    private static NewRewriteRule delayed(Action action, String delay) {
        return new NewRewriteRule("", "a.com", "/x", false, "", action, null, null, null, delay, null);
    }

    @Test
    void delay_aloneOrWithAMock_isMilliseconds() {
        RewriteRule alone = parsed(delayed(Action.DELAY, " 3000 "));
        assertEquals(3000, alone.delayMs());
        assertFalse(alone.mock());
        RewriteRule mock = parsed(delayed(Action.MOCK, "1500"));
        assertTrue(mock.mock());
        assertEquals(1500, mock.delayMs());
        assertNull(parsed(delayed(Action.MOCK, " ")).delayMs());
        for (String wrong : new String[]{"", null, "0", "120001", "3s", "1.5", "-1"}) {
            assertEquals(List.of(RewriteRules.P_DELAY_INVALID), codes(delayed(Action.DELAY, wrong)), wrong);
        }
        assertEquals(List.of(RewriteRules.P_DELAY_INVALID), codes(delayed(Action.MOCK, "3s")));
    }

    @Test
    void url_changesTheQuery_orReplacesInThePathAndQuery() {
        RewriteRule query = parsed(rule(Action.URL, null, List.of(new Header(" q ", " a&b "), new Header("token", null)), null, null));
        assertEquals(List.of(new QueryOp("q", "a&b"), new QueryOp("token", null)), query.query());
        assertTrue(query.urlReplace().isEmpty());
        RewriteRule replace = parsed(rule(Action.URL, null, null, null, Body.replace(List.of(new Replace("/v([0-9])/", "/api/$1/", true)))));
        assertEquals(List.of(new RewriteRule.Replace("/v([0-9])/", "/api/$1/", true)), replace.urlReplace());
        assertTrue(replace.query().isEmpty());
        assertNull(replace.requestBody());
        assertEquals(List.of(RewriteRules.P_QUERY_INVALID), codes(rule(Action.URL, null, List.of(new Header("", "1")), null, null)));
        assertEquals(List.of(RewriteRules.P_RULE_NO_ACTION), codes(rule(Action.URL, null, List.of(), null, null)));
        assertEquals(List.of(RewriteRules.P_REPLACE_ITEM), codes(rule(Action.URL, null, null, null, Body.replace(List.of(new Replace("", "x", false))))));
    }

    @Test
    void wrongInput_isRefusedByOeProxysCheck() {
        assertEquals(List.of(RewriteRules.P_STATUS_INVALID), codes(rule(Action.STATUS, null, null, "abc", null)));
        assertEquals(List.of(RewriteRules.P_STATUS_INVALID), codes(rule(Action.STATUS, null, null, "999", null)));
        assertEquals(List.of(RewriteRules.P_STATUS_INVALID), codes(rule(Action.STATUS, null, null, "", null)));
        assertEquals(List.of(RewriteRules.P_HEADER_INVALID), codes(rule(Action.HEADER, Side.RESPONSE, List.of(new Header("", "1")), null, null)));
        assertEquals(List.of(RewriteRules.P_HEADER_PROTECTED), codes(rule(Action.HEADER, Side.RESPONSE, List.of(new Header("Content-Length", "1")), null, null)));
        assertEquals(List.of(RewriteRules.P_RULE_NO_ACTION), codes(rule(Action.HEADER, Side.RESPONSE, List.of(), null, null)));
        assertEquals(List.of(RewriteRules.P_REPLACE_ITEM), codes(rule(Action.RESPONSE_BODY, null, null, null, Body.replace(List.of(new Replace("", "x", false))))));
        assertEquals(List.of(RewriteRules.P_REGEX_INVALID), codes(rule(Action.RESPONSE_BODY, null, null, null, Body.replace(List.of(new Replace("(", "x", true))))));
        assertEquals(List.of(RewriteRules.P_HOST_INVALID), codes(new NewRewriteRule("", "", "", false, "", Action.STATUS, null, null, "200", null)));
        assertEquals(List.of(RewriteRules.P_METHOD_INVALID), codes(new NewRewriteRule("", "a.com", "", false, "GE T", Action.STATUS, null, null, "200", null)));
        assertEquals(List.of(RewriteRules.P_PATH_INVALID), codes(new NewRewriteRule("", "a.com", "v1", false, "", Action.STATUS, null, null, "200", null)));
    }

    @Test
    void headerTemplates_areAcceptedOnTheirSide() {
        assertEquals(List.of(), codes(rule(Action.HEADER, Side.RESPONSE, NewRewriteRule.RESPONSE_TEMPLATES, null, null)));
        assertEquals(List.of(), codes(rule(Action.MOCK, null, NewRewriteRule.RESPONSE_TEMPLATES, "200", null)));
        assertEquals(List.of(), codes(rule(Action.HEADER, Side.REQUEST, NewRewriteRule.REQUEST_TEMPLATES, null, null)));
        for (var b : NewRewriteRule.RESPONSE_BUNDLES) assertEquals(List.of(), codes(rule(Action.HEADER, Side.RESPONSE, b.headers(), null, null)), b.key());
        for (var b : NewRewriteRule.REQUEST_BUNDLES) assertEquals(List.of(), codes(rule(Action.HEADER, Side.REQUEST, b.headers(), null, null)), b.key());
    }

    @Test
    void appendedToRules_staysValid() {
        String rules = Rewrite.withRule("- match: { host: a.com }\n  response: { status: 204 }\n",
                rule(Action.RESPONSE_BODY, null, null, null, Body.text("x\n")).yaml());
        assertEquals(2, RewriteRules.parse(rules).rules().size());
    }
}
