package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;

import java.util.regex.PatternSyntaxException;

import static org.junit.jupiter.api.Assertions.*;

class TextFilterTest {

    private static final long LATER = Long.MAX_VALUE;

    private static boolean find(String filter, String text) {
        return TextFilter.parse(filter).find(text, System.nanoTime() + 1_000_000_000L);
    }

    @Test
    void blankAndStarsOnlyFilterNothing() {
        assertNull(TextFilter.parse(null));
        assertNull(TextFilter.parse("  "));
        assertNull(TextFilter.parse("*"));
        assertNull(TextFilter.parse("**"));
        assertNull(TextFilter.parse("//"));
    }

    @Test
    void plainTextIsFoundAnywhereIgnoringCase() {
        assertTrue(find("token", "Authorization: Bearer TOKEN123"));
        assertFalse(find("token", "Authorization: Bearer"));
        assertFalse(TextFilter.parse("token").regex());
    }

    @Test
    void plainTextCharactersAreNotRegex() {
        assertTrue(find("a.b(c)", "x a.b(c) y"));
        assertFalse(find("a.b", "axb"));
        assertTrue(find("/api", "https://h/api/v1")); // one slash is text
    }

    @Test
    void starMatchesAnyRunIncludingLineBreaks() {
        assertTrue(find("api/*/users", "https://h/api/v2/users?x=1"));
        assertTrue(find("api*users", "https://h/apiusers"));
        assertFalse(find("api/*/users", "https://h/api/v2/groups"));
        assertTrue(find("{\"id\"*42", "{\"id\":\n  42}"));
        assertTrue(find("*.png", "https://h/a/logo.png"));
    }

    @Test
    void slashesMakeARegex() {
        TextFilter f = TextFilter.parse("/v\\d+/users$/");
        assertTrue(f.regex());
        assertTrue(f.find("https://h/v12/users", LATER));
        assertFalse(f.find("https://h/vx/users", LATER));
        assertTrue(find("/USERS/", "users"));
        assertFalse(find("/(?-i)USERS/", "users"));
    }

    @Test
    void badRegexThrows() {
        assertThrows(PatternSyntaxException.class, () -> TextFilter.parse("/(abc/"));
    }

    @Test
    void slowSearchStopsAtItsDeadline() {
        // A deadline already past: the search gives up once it has read a few thousand characters.
        String text = "a".repeat(100_000);
        long past = System.nanoTime() - 1;
        assertThrows(TextFilter.TooSlow.class, () -> TextFilter.parse("/a+b/").find(text, past));
        assertThrows(TextFilter.TooSlow.class, () -> TextFilter.parse("a*b").find(text, past));
        assertTrue(TextFilter.parse("aaa").find(text, past)); // found before it looked at the clock
    }

    @Test
    void nullTextIsNoMatch() {
        assertFalse(TextFilter.parse("x").find(null, LATER));
    }
}
