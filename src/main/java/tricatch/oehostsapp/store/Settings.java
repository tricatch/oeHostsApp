package tricatch.oehostsapp.store;

import tricatch.oehostsapp.net.Network;

import java.util.ArrayList;
import java.util.List;

/** App settings, the {@code settings} part of the data file. */
public final class Settings {

    public static final int DEFAULT_FWDPROXY_PORT = 36980;
    public static final int DEFAULT_MCP_PORT = 36981;

    /**
     * The proxy service (proxy for Chrome and phones, and the shared hosts / phone setup pages): its
     * port. It always listens on every interface; other devices are allowed one by one on screen.
     * Older files' binding, Basic authentication and separate web service are ignored.
     */
    public static class ForwardProxy {
        public int port = DEFAULT_FWDPROXY_PORT;
        /** Devices answered on screen, oldest first; kept until removed on the proxy service page. */
        public List<Device> devices = new ArrayList<>();
    }

    /**
     * A device other than this PC and the answer given for it, with the model and OS its requests
     * named (null until one did; only a hint, see {@code proxy.ClientAccess.seen}).
     */
    public static class Device {
        public String ip;
        public boolean allowed;
        public String model;
        public String os;

        public Device() {}

        public Device(String ip, boolean allowed, String model, String os) {
            this.ip = ip;
            this.allowed = allowed;
            this.model = model;
            this.os = os;
        }
    }

    /** The embedded reverse proxy's binding (a network card's address is bound together with 127.0.0.1). */
    public static class ReverseProxy {
        public String bind = Network.ALL;
    }

    /** The SSL proxy: its switch and the domains it decrypts, as typed ({@code proxy.SslRules}' lines). */
    public static class SslProxy {
        public boolean enabled;
        public String domains = "";
    }

    /**
     * The proxy the app's own proxies connect through: its switch, {@code host:port} and what is
     * connected to directly all the same, as typed ({@code proxy.ExternalProxy}).
     */
    public static class ExternalProxy {
        public boolean enabled;
        public String server = "";
        public String bypass = "";
    }

    /** The hosts the proxy service refuses: the switch and the list as typed ({@code proxy.HostList}'s lines). */
    public static class Blocking {
        public boolean enabled;
        public String hosts = "";
    }

    /**
     * The Network tab's Rewrite: its switch and the rules as typed (oe-proxy's {@code RewriteRules}
     * YAML), put in force by {@code proxy.Rewrite}.
     */
    public static class Rewrite {
        public boolean enabled;
        public String rules = "";
    }

    /**
     * The MCP server for AI coding tools ({@code mcp.McpServer}): on by default, read-only, and only
     * on 127.0.0.1; a client needs the access token ({@code Store.Data.mcpToken}, kept out of the
     * settings so a backup never carries it), which only this PC's settings screen shows.
     */
    public static class Mcp {
        public boolean enabled = true;
        public int port = DEFAULT_MCP_PORT;
        /** Whether the tools also offer what the Network tab captured (secrets replaced by tags); on by default. */
        public boolean traffic = true;
    }

    /** One preset: a name and the value it puts into a launcher field. */
    public static class Preset {
        public String name;
        public String value;

        public Preset() {}

        public Preset(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }

    /** A preset editor's text as typed (comments included) and the entries parsed from it. */
    public static class PresetList {
        public List<Preset> items = new ArrayList<>();
        /** Null until the editor saved once; the text is then rebuilt from {@link #items}. */
        public String text;

        /** The editor text: as typed, or one line per entry. */
        public String editorText() {
            if (text != null) return text;
            StringBuilder b = new StringBuilder();
            for (Preset p : items) b.append(p.name).append(" | ").append(p.value).append('\n');
            return b.toString();
        }

        /**
         * Appends the entries of {@code add} this list lacks (same name and value), as lines of the
         * editor text too.
         */
        void merge(List<Preset> add) {
            if (add == null) return;
            StringBuilder more = new StringBuilder();
            for (Preset p : add) {
                if (p == null || p.name == null || p.value == null) continue;
                if (items.stream().anyMatch(q -> p.name.equals(q.name) && p.value.equals(q.value))) continue;
                items.add(new Preset(p.name, p.value));
                more.append(p.name).append(" | ").append(p.value).append('\n');
            }
            if (text == null || more.isEmpty()) return;
            text = (text.isEmpty() || text.endsWith("\n") ? text : text + "\n") + more;
        }

        /** Replaces the list with an editor text: the text is kept as typed, the entries parsed from it. */
        public void replaceText(String editorText) {
            text = editorText;
            items = parsePresets(editorText);
        }
    }

    /** Entries a preset list keeps; the rest of the lines are dropped. */
    public static final int MAX_PRESETS = 500;

    /**
     * The entries of a preset text, "name | value" per line. Blank lines, comments and malformed
     * lines (see {@link #presetLine}) are skipped; entries past {@link #MAX_PRESETS} are dropped.
     */
    public static List<Preset> parsePresets(String text) {
        List<Preset> out = new ArrayList<>();
        for (String line : (text == null ? "" : text).split("\n")) {
            Preset p = presetLine(line);
            if (p != null && out.size() < MAX_PRESETS) out.add(p);
        }
        return out;
    }

    /** A preset line starting with {@code #}; a {@code #} later in a line is not a comment (URLs carry fragments). */
    public static boolean isPresetComment(String line) {
        return line.strip().startsWith("#");
    }

    /** The entry on one preset line, or null for a blank line, a comment or a malformed line. */
    public static Preset presetLine(String line) {
        if (line.isBlank() || isPresetComment(line)) return null;
        int i = line.indexOf('|');
        if (i < 0) return null;
        String name = line.substring(0, i).strip(), value = line.substring(i + 1).strip();
        if (name.isEmpty() || value.isEmpty() || name.length() > 200 || value.length() > 4096
                || (name + value).chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return new Preset(name, value);
    }

    /** The main window's last normal bounds and state, and the shared list/panel sizes. */
    public static class Window {
        /** Null until the window has been moved or resized. */
        public Integer x, y, width, height;
        public boolean maximized;
        /** Left list width shared by every screen, once the user has dragged it. */
        public Integer sidebarWidth;
        /** Width of the right-hand panel (oeHosts launcher, oeProxy routes), shared likewise. */
        public Integer rightPanelWidth;
        /** Height of the list search panel (oeHosts, oeProxy), shared likewise; null: 30% of the list. */
        public Integer searchHeight;
    }

    /** The Network tab's detail switches and search history, kept across starts. */
    public static class Monitor {
        /** Headers, cookies and form/JSON members by name instead of as sent. */
        public boolean sortByName;
        /** Values of those lines start in one column. */
        public boolean alignValues;
        /** The search's last condition sets used to filter, newest first (at most {@link #SEARCH_HISTORY_MAX}). */
        public List<SearchSet> searchHistory = new ArrayList<>();
        /** The search's last single conditions entered, newest first (at most {@link #SEARCH_HISTORY_MAX}). */
        public List<SearchCondition> searchConditionHistory = new ArrayList<>();

        public static final int SEARCH_HISTORY_MAX = 15;
    }

    /** A set of search conditions as the Network tab used it: joined all by AND or all by OR. */
    public static class SearchSet {
        /** One search from its first condition until its conditions are cleared: its changes update this entry. */
        public String id;
        public boolean all = true;
        public List<SearchCondition> conditions = new ArrayList<>();

        public SearchSet() {}

        public SearchSet(String id, boolean all, List<SearchCondition> conditions) {
            this.id = id;
            this.all = all;
            this.conditions = conditions;
        }
    }

    /** One search condition: where it looks ({@code url}, {@code request}, {@code response}, {@code any}) and the expression. */
    public static class SearchCondition {
        public String where;
        public String text;

        public SearchCondition() {}

        public SearchCondition(String where, String text) {
            this.where = where;
            this.text = text;
        }
    }

    public ForwardProxy fwdproxy = new ForwardProxy();
    public ReverseProxy reverseProxy = new ReverseProxy();
    public SslProxy sslProxy = new SslProxy();
    public ExternalProxy externalProxy = new ExternalProxy();
    public Blocking blocking = new Blocking();
    public Rewrite rewrite = new Rewrite();
    public Mcp mcp = new Mcp();
    public PresetList userAgentPresets = new PresetList();
    public PresetList openUrlPresets = new PresetList();
    public Window window = new Window();
    public Monitor monitor = new Monitor();
    /** UI language ("en"/"ko"); null follows the OS locale. */
    public String lang;
    /**
     * Font size the whole UI is scaled to (FlatLaf zoom: text, icons, spacing alike), in points of
     * the look and feel's default font; null keeps the default size.
     */
    public Integer fontSize;
    /**
     * What the window's close button does while the tray icon is there: {@code "tray"} hides the
     * window, {@code "quit"} quits; anything else (null) asks each time.
     */
    public String closeAction;
    /** Folder the CA import dialog last picked a file from. */
    public String caImportDir;

    /** Fills parts a data file left out (an older or hand-edited file), so callers never see null. */
    void fillDefaults() {
        if (fwdproxy == null) fwdproxy = new ForwardProxy();
        if (fwdproxy.devices == null) fwdproxy.devices = new ArrayList<>();
        fwdproxy.devices.removeIf(d -> d == null || d.ip == null || d.ip.isBlank());
        if (reverseProxy == null) reverseProxy = new ReverseProxy();
        if (sslProxy == null) sslProxy = new SslProxy();
        if (sslProxy.domains == null) sslProxy.domains = "";
        if (externalProxy == null) externalProxy = new ExternalProxy();
        if (externalProxy.server == null) externalProxy.server = "";
        if (externalProxy.bypass == null) externalProxy.bypass = "";
        if (blocking == null) blocking = new Blocking();
        if (blocking.hosts == null) blocking.hosts = "";
        if (rewrite == null) rewrite = new Rewrite();
        if (rewrite.rules == null) rewrite.rules = "";
        if (mcp == null) mcp = new Mcp();
        if (userAgentPresets == null) userAgentPresets = new PresetList();
        if (openUrlPresets == null) openUrlPresets = new PresetList();
        if (userAgentPresets.items == null) userAgentPresets.items = new ArrayList<>();
        if (openUrlPresets.items == null) openUrlPresets.items = new ArrayList<>();
        if (window == null) window = new Window();
        if (monitor == null) monitor = new Monitor();
        if (monitor.searchHistory == null) monitor.searchHistory = new ArrayList<>();
        for (SearchSet set : monitor.searchHistory) if (set.id == null) set.id = java.util.UUID.randomUUID().toString();
        if (monitor.searchConditionHistory == null) monitor.searchConditionHistory = new ArrayList<>();
        if (reverseProxy.bind == null || reverseProxy.bind.isBlank()) reverseProxy.bind = Network.ALL;
        reverseProxy.bind = reverseProxy.bind.strip();
    }
}
