package tricatch.oehostsapp.ui;

import org.junit.jupiter.api.Test;
import tricatch.oehostsapp.store.Settings;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SearchConditionsTest {

    private static Settings.SearchSet set(String id, boolean all, String... whereText) {
        List<Settings.SearchCondition> cs = new ArrayList<>();
        for (int i = 0; i < whereText.length; i += 2) cs.add(new Settings.SearchCondition(whereText[i], whereText[i + 1]));
        return new Settings.SearchSet(id, all, cs);
    }

    private static String text(Settings.SearchSet s) {
        StringBuilder b = new StringBuilder(s.id + (s.all ? " AND:" : " OR:"));
        for (Settings.SearchCondition c : s.conditions) b.append(c.where).append('=').append(c.text).append(';');
        return b.toString();
    }

    @Test
    void oneSearchIsOneEntryWhateverItBecomes() {
        List<Settings.SearchSet> h = new ArrayList<>();
        SearchConditions.pushed(h, set("s1", true, "url", "api"));
        SearchConditions.pushed(h, set("s1", true, "url", "api", "res", "error"));
        SearchConditions.pushed(h, set("s1", false, "url", "api", "res", "error"));
        SearchConditions.pushed(h, set("s1", false, "res", "error")); // a condition removed
        assertEquals(1, h.size());
        assertEquals("s1 OR:res=error;", text(h.get(0)));
    }

    @Test
    void anotherSearchIsAnotherEntryAndTheSameConditionsAreKeptOnce() {
        List<Settings.SearchSet> h = new ArrayList<>();
        SearchConditions.pushed(h, set("s1", true, "url", "api"));
        SearchConditions.pushed(h, set("s2", true, "req", "token"));
        assertEquals(2, h.size());
        SearchConditions.pushed(h, set("s3", true, "url", "api")); // the same as s1, searched again
        assertEquals(2, h.size());
        assertEquals("s3 AND:url=api;", text(h.get(0)));
        assertEquals("s2 AND:req=token;", text(h.get(1)));
    }

    @Test
    void keepsTheNewestOnes() {
        int max = Settings.Monitor.SEARCH_HISTORY_MAX;
        List<Settings.SearchSet> h = new ArrayList<>();
        for (int i = 0; i < max + 2; i++) SearchConditions.pushed(h, set("s" + i, true, "url", "a" + i));
        assertEquals(max, h.size());
        assertEquals("s" + (max + 1) + " AND:url=a" + (max + 1) + ";", text(h.get(0)));
        assertEquals("s2 AND:url=a2;", text(h.get(max - 1)));
    }

    @Test
    void singleConditionsMoveUpAndKeepTheNewestOnes() {
        int max = Settings.Monitor.SEARCH_HISTORY_MAX;
        List<Settings.SearchCondition> h = new ArrayList<>();
        for (int i = 0; i < max + 2; i++) SearchConditions.pushed(h, new Settings.SearchCondition("url", "a" + i));
        SearchConditions.pushed(h, new Settings.SearchCondition("url", "a5")); // entered again
        assertEquals(Settings.Monitor.SEARCH_HISTORY_MAX, h.size());
        assertEquals("a5", h.get(0).text);
        assertEquals("a" + (max + 1), h.get(1).text);
        SearchConditions.pushed(h, new Settings.SearchCondition("res", "a5")); // another place: another entry
        assertEquals("res", h.get(0).where);
        assertEquals("a5", h.get(1).text);
    }
}
