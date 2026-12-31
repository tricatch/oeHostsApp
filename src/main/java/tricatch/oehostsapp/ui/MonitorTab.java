package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.BuildInfo;
import tricatch.oehostsapp.Listeners;
import tricatch.oehostsapp.mcp.Traffic;
import tricatch.oehostsapp.proxy.Captured;
import tricatch.oehostsapp.proxy.CurlCommand;
import tricatch.oehostsapp.proxy.DecryptedRequests;
import tricatch.oehostsapp.proxy.ForwardMonitor;
import tricatch.oehostsapp.proxy.ForwardProxy;
import tricatch.oehostsapp.proxy.HarFile;
import tricatch.oehostsapp.proxy.ProxyMonitor;
import tricatch.oehostsapp.proxy.ProxyRuntime;
import tricatch.oehostsapp.proxy.Resend;
import tricatch.oehostsapp.proxy.Rewrite;
import tricatch.oehostsapp.proxy.SslProxy;
import tricatch.oehostsapp.proxy.TextFilter;
import tricatch.oehostsapp.store.Store;

import com.fasterxml.jackson.databind.JsonNode;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.JTableHeader;
import java.awt.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import tricatch.oehostsapp.proxy.NewRewriteRule.Action;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The Network screen (request table on top, detail tabs below): everything that passes the two
 * proxies while capturing.
 * <ul>
 *   <li>the reverse proxy's requests ({@link ProxyMonitor}): vhosts and what the SSL proxy decrypts;</li>
 *   <li>the proxy service's traffic ({@link ForwardMonitor}): plain HTTP whole, tunnels as gray
 *   CONNECT rows without content (right-click adds the domain to the SSL proxy).</li>
 * </ul>
 * Both report on their own threads into one queue, which the event thread works off in batches: a
 * page opens dozens of tunnels and hundreds of requests at once. Stopping the capture unsubscribes
 * from both, so neither builds events or collects bodies.
 */
@SuppressWarnings("serial") // a Swing component, never serialized
public final class MonitorTab extends JPanel {

    private static final String[] TABS = {"header", "cookie", "request", "response", "websocket"};
    /** The oldest rows are dropped beyond this, counted apart for content and tunnels so tunnels never push content out. */
    private static final int MAX_ROWS = 2000;
    /** The oldest rows' bodies and WebSocket messages are dropped beyond this many bytes in all. */
    private static final long MAX_BODY_BYTES = 96L * 1024 * 1024;
    private static final int FLUSH_MS = 120;
    /** An open tunnel's counters are repainted this often. */
    private static final int LIVE_MS = 1000;
    /** The reverse proxy's events come from worker threads: a request may be reported just after its tunnel closed. */
    private static final int DECRYPTED_GRACE_MS = 600;
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    static final String MENU_STYLE = "selectionInsets:0,6,0,6; selectionArc:6;"
            + " selectionBackground:#dff2b8; selectionForeground:#3a6b10";
    private static final String[] COLUMNS = {"method", "host", "path", "protocol", "start", "duration", "code", "size"};
    /** Indexes into {@link #COLUMNS}. */
    private static final int METHOD = 0, HOST = 1, PATH = 2, PROTOCOL = 3, START = 4, DURATION = 5, CODE = 6, SIZE = 7;
    private static final Color AMBER = new Color(0xb8860b);
    private static final Color TUNNEL_TEXT = new Color(0x9aa0a6);
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS");
    /** The filter "with content only"; static, so a rebuild of the window keeps it. Not saved. */
    private static boolean contentOnly;
    /** The most one row may take to be searched; a longer one is left out (and the bar says so). */
    private static final long SEARCH_ROW_NANOS = 100_000_000L;
    /**
     * Headers, cookies and form/JSON members by name instead of as sent. Read from
     * {@code settings.monitor} when the tab is built and saved there on every click.
     */
    static boolean sortByName;
    /** Values of those lines start in one column (names padded to the longest); kept like {@link #sortByName}. */
    static boolean alignValues;
    /** The detail tabs the sort and align switches apply to (Headers, Cookies, Request, Response). */
    private static final int SORTABLE_TABS = 4;
    /** The detail tabs drawn with a rule under each line (Headers, Cookies); every tab has the taller lines. */
    private static final int RULED_TABS = 2;

    /** Everything seen for one request or tunnel. Only touched on the EDT. */
    private static final class Row {
        final String rid;
        long reqTs, resTs, endTs;
        String method = "-", host = "-", path = "-";
        List<String> reqHeaders = List.of(), resHeaders = List.of();
        byte[] reqBody, resBody;
        Integer code;
        final FrameLog ws = new FrameLog();

        // Of the proxy service's rows only.
        boolean forward, tunnel, decryptedWithoutRequest, untracked;
        boolean reqTooLarge, resTooLarge;
        int port;
        String url, client;
        ForwardMonitor.Failure failure;
        long sent, received;
        /** While it is open, for the counters; dropped at the end, so the row alone holds the bodies. */
        ForwardMonitor.Exchange live;

        long bodyBytes;
        boolean bodiesDropped;

        /**
         * A request the SSL proxy decrypted (its Host was selected when it came), or a tunnel to such
         * a domain that left no request: the only rows the search fields look at.
         */
        boolean ssl;
        /** The search ({@link #searchGen}) {@link #searchHit} was worked out for; -1 after a change. */
        int searchGen = -1;
        boolean searchHit;

        // Of the reverse proxy's rows only: what Rewrite changed (REQ_REWRITE / RES_REWRITE).
        /** The headers as sent upstream / to the client after Rewrite, or null when it changed none. */
        List<String> reqSent, resSent;
        /** The Rewrite rules that applied, in order, without repeats. */
        final java.util.LinkedHashSet<String> rewriteRules = new java.util.LinkedHashSet<>();
        /** Why a rule's change was not made ({@code RewriteRules.N_*}), or null. */
        String rewriteNote;
        /** Rewrite answered the request itself: it never went upstream. */
        boolean mocked;

        boolean rewritten() {
            return !rewriteRules.isEmpty();
        }

        /** Rewrite answered as a Mock rule says; not when it could only answer with an error. */
        boolean mock() {
            return mocked && !Rewrite.failed(rewriteNote);
        }

        /** The request headers as they went upstream. */
        List<String> reqShown() {
            return reqSent != null ? reqSent : reqHeaders;
        }

        /** The response headers as they went to the client. */
        List<String> resShown() {
            return resSent != null ? resSent : resHeaders;
        }

        Row(String rid) {
            this.rid = rid;
        }

        long sent() {
            return live != null ? live.sent() : sent;
        }

        long received() {
            return live != null ? live.received() : received;
        }
    }

    /** A decrypted tunnel that ended, until it is known whether a request of it was seen. */
    private record Ended(ForwardMonitor.Exchange tunnel, long due) {}

    private final AppContext ctx;
    private final List<Row> rows = new ArrayList<>();
    /** The rows the filter lets through, in the table's order. */
    private final List<Row> visible = new ArrayList<>();
    private final Map<String, Row> byRid = new HashMap<>();
    private final Model model = new Model();
    private final JTable table;
    private final JPanel tableCards = new JPanel(new CardLayout());
    private final JLabel emptyText = new JLabel();
    private final JTextArea[] panels = new JTextArea[TABS.length];
    private static final int REQUEST_TAB = 2, RESPONSE_TAB = 3;
    /** By tab, for the two body tabs only. */
    private final JPanel[] imageCards = new JPanel[TABS.length];
    private final JLabel[] imageInfo = new JLabel[TABS.length];
    private final ImageView[] imageViews = new ImageView[TABS.length];
    /** The body shown, or being decoded, as a picture. */
    private final byte[][] imageBodies = new byte[TABS.length][];
    private final JPanel panelCards = new JPanel(new CardLayout());
    private final List<JLabel> tabButtons = new ArrayList<>();
    private JButton sortBtn, alignBtn;
    /** The row whose details are shown (index into {@link #visible}), or -1. */
    private int shownIndex = -1;

    private final Queue<Object> incoming = new ConcurrentLinkedQueue<>();
    private final ProxyMonitor monitor = new ProxyMonitor(incoming::add);
    /** What the MCP traffic tools read ({@link Traffic}); registered while this screen exists. */
    private final java.util.function.Supplier<Traffic.Snapshot> trafficSource = this::trafficSnapshot;
    private Listeners.Subscription forwardCapture;
    private final DecryptedRequests decrypted = new DecryptedRequests();
    private final List<Ended> endedDecrypted = new ArrayList<>();
    private final Timer flushTimer = new Timer(FLUSH_MS, e -> flushEvents());
    private final Timer liveTimer = new Timer(LIVE_MS, e -> repaintLive());
    private long bodyBytes;
    private long clearedAt;
    private int contentRows, tunnelRows;

    private JButton recordBtn, clearBtn;
    /** {@code [capture | clear]}: white while capturing, like the SSL proxy's pair while it is on. */
    private JPanel capturePair;
    private JButton filterBtn;
    private boolean recording = true;
    private final SearchConditions search;
    /** The generation of the search the rows' {@code searchHit} are for. */
    private int searchGen;
    /** A row was left out because searching it took too long. */
    private boolean searchTooSlow;
    private Runnable gotoCa = () -> {};
    private final SslProxyControls ssl;
    private final BlockControls blocking;
    private final RewriteControls rewrite;

    public MonitorTab(AppContext ctx) {
        super(new BorderLayout());
        this.ctx = ctx;
        sortByName = ctx.settings(st -> st.monitor.sortByName);
        alignValues = ctx.settings(st -> st.monitor.alignValues);
        ssl = new SslProxyControls(ctx, () -> gotoCa.run());
        blocking = new BlockControls(ctx);
        rewrite = new RewriteControls(ctx, ssl::addDomain);
        table = new JTable(model) {
            @Override
            public String getToolTipText(java.awt.event.MouseEvent e) {
                int r = rowAtPoint(e.getPoint());
                if (r < 0 || r >= visible.size()) return null;
                Row x = visible.get(r);
                return x.mock() ? mockTip(url(x), ctx.m("app.monitor.detail.rewrite.mock.value"), x.rewriteRules) : Ui.plain(url(x));
            }
        };
        setBackground(Color.WHITE);
        tableCards.setBackground(Color.WHITE);
        panelCards.setBackground(Color.WHITE);

        table.setFont(Ui.font(Font.PLAIN, 12.5f));
        table.setRowHeight(Ui.px(28));
        table.setShowGrid(false);
        table.setShowHorizontalLines(true);
        table.setGridColor(new Color(0xf3f3f3));
        table.setIntercellSpacing(new Dimension(0, Ui.px(1)));
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setSelectionBackground(new Color(0xf5fbec));
        table.setSelectionForeground(Ui.TEXT);
        table.setFillsViewportHeight(true);
        JTableHeader th = table.getTableHeader();
        th.setReorderingAllowed(false);
        th.setFont(Ui.font(Font.BOLD, 11.5f));
        th.setBackground(new Color(0xf5fbec));
        th.setForeground(Ui.MUTED);
        th.putClientProperty("FlatLaf.style", "separatorColor:#e6f0d8; bottomSeparatorColor:#e6f0d8; height:30");
        Icon mockBadge = Ui.badge(ctx.m("app.rewrite.badge.mock"));
        DefaultTableCellRenderer cell = new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean focus, int r, int c) {
                super.getTableCellRendererComponent(t, v, sel, false, r, c);
                setBorder(Ui.pad(0, 10, 0, 10));
                setFont(c == PATH || c == SIZE ? Ui.mono(12f) : t.getFont());
                setForeground(r < visible.size() && visible.get(r).tunnel ? TUNNEL_TEXT : Ui.TEXT);
                if (c == CODE && v instanceof Integer code) setForeground(code >= 500 ? Ui.DANGER : code >= 400 ? AMBER : Ui.BC700);
                // Not encrypted: the exception among the rows.
                if (c == PROTOCOL && ("HTTP".equals(v) || "WS".equals(v))) setForeground(AMBER);
                // In front of the path: answered by a Mock rule, or changed by Rewrite.
                Row x = c == PATH && r < visible.size() ? visible.get(r) : null;
                setIcon(x == null || !x.rewritten() ? null : x.mock() ? mockBadge : Ui.icon("pencil-sparkles", 13, Ui.BC700));
                setHorizontalAlignment(c >= DURATION ? RIGHT : LEFT);
                return this;
            }
        };
        // Every cell comes from the network: it must stay text.
        cell.putClientProperty("html.disable", Boolean.TRUE);
        table.setDefaultRenderer(Object.class, cell);
        table.setDefaultRenderer(Integer.class, cell);
        int[] widths = {106, 220, 370, 84, 110, 90, 70, 90}; // the method column fits CONNECT in the smallest window
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(Ui.px(widths[i]));
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) populate(table.getSelectedRow());
        });

        JScrollPane ts = Ui.plainScroll(table);
        ts.getViewport().setBackground(Color.WHITE);
        tableCards.add(ts, "table");
        tableCards.add(emptyPanel(), "empty");
        java.awt.event.MouseAdapter menu = new java.awt.event.MouseAdapter() {
            // The menu's trigger is the press on macOS and Linux, the release on Windows.
            @Override
            public void mousePressed(java.awt.event.MouseEvent e) {
                if (e.isPopupTrigger()) rowMenu(e);
            }

            @Override
            public void mouseReleased(java.awt.event.MouseEvent e) {
                if (e.isPopupTrigger()) rowMenu(e);
            }
        };
        table.addMouseListener(menu);

        search = new SearchConditions(ctx, this::searched);
        JPanel top = new JPanel(new BorderLayout());
        top.setBackground(Color.WHITE);
        top.add(search.strip(), BorderLayout.NORTH);
        top.add(tableCards, BorderLayout.CENTER);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, buildDetail());
        split.setResizeWeight(0.55);
        split.setDividerSize(Ui.px(5));
        split.setBorder(null);
        split.setContinuousLayout(true);
        Ui.lineDivider(split);
        add(split, BorderLayout.CENTER);
        refilter(); // what the search kept from before a rebuild
        showSearchResult();
        populate(-1);
        showCard();
        startCapture();
        flushTimer.start();
        liveTimer.start();
        Traffic.setSource(trafficSource);
    }

    void onGotoCa(Runnable r) {
        gotoCa = r;
    }

    void showBlockSettings() {
        blocking.open();
    }

    void showSslSettings() {
        ssl.openSettings();
    }

    void showRewriteSettings() {
        rewrite.open();
    }

    private JComponent emptyPanel() {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBackground(Color.WHITE);
        emptyText.setFont(Ui.font(Font.PLAIN, 13.5f));
        emptyText.setForeground(Ui.MUTED);
        p.add(emptyText);
        return p;
    }

    /**
     * The right-click menu of a row: a tunnel's adds its domain to the SSL proxy; a request can be
     * sent again as it is or edited, copied as curl and saved as HAR; one that passed oe-proxy makes a Rewrite rule
     * from it, which cannot change what the proxy service relays itself (its rows say so).
     */
    private void rowMenu(java.awt.event.MouseEvent e) {
        int r = table.rowAtPoint(e.getPoint());
        if (r < 0 || r >= visible.size()) return;
        table.setRowSelectionInterval(r, r);
        Row x = visible.get(r);
        JPopupMenu menu;
        if (x.tunnel) {
            menu = ssl.domainMenu(x.host, x.port);
            menu.addSeparator();
            menu.add(menuItem(ctx.m("app.rewrite.menu.tunnel"), false, null));
        } else if (x.forward) {
            menu = new JPopupMenu();
            requestItems(menu, x);
            menu.addSeparator();
            menu.add(menuItem(ctx.m("app.rewrite.menu.forward"), false, null));
        } else {
            menu = new JPopupMenu();
            requestItems(menu, x);
            menu.addSeparator();
            String draftable = "-".equals(x.method) || "-".equals(x.host) ? null : x.method;
            boolean ok = draftable != null;
            menu.add(menuItem(ctx.m("app.rewrite.menu.new"), ok,
                    () -> newRule(new RewriteWizard.Prefill(x.method, x.host, x.path), Action.RESPONSE_BODY)));
            Draft req = draft(x.reqBody, x.reqShown(), x.reqTooLarge, x.bodiesDropped);
            menu.add(bodyItem("app.rewrite.menu.reqBody", ok, req.text == null ? req.why : null,
                    () -> newRule(new RewriteWizard.Prefill(x.method, x.host, x.path, null, req.text, null, null), Action.REQUEST_BODY)));
            Draft res = draft(x.resBody, x.resShown(), x.resTooLarge, x.bodiesDropped);
            menu.add(bodyItem("app.rewrite.menu.body", ok, res.text == null ? res.why : null,
                    () -> newRule(new RewriteWizard.Prefill(x.method, x.host, x.path, res.text, null, null, null), Action.RESPONSE_BODY)));
            // A Mock of the whole response: its status, its type and its body (none is fine; one that
            // cannot be shown as text is not, the Mock would answer without it).
            String mockWhy = x.code == null ? "app.rewrite.menu.why.noResponse"
                    : res.text == null && !"app.rewrite.menu.why.none".equals(res.why) ? res.why : null;
            String type = ProxyMonitor.header(x.resShown(), "Content-Type");
            menu.add(bodyItem("app.rewrite.menu.mock", ok, mockWhy,
                    () -> newRule(new RewriteWizard.Prefill(x.method, x.host, x.path, res.text, null, x.code, type), Action.MOCK)));
            if (x.rewritten()) {
                menu.addSeparator();
                menu.add(menuItem(ctx.m("app.rewrite.menu.edit"), true, rewrite::open));
            }
        }
        menu.addSeparator();
        menu.add(blocking.menuItem(x.host));
        menu.show(table, e.getX(), e.getY());
    }

    private void requestItems(JPopupMenu menu, Row r) {
        Captured x = captured(r);
        String why = "-".equals(r.method) || "-".equals(r.host) || r.reqHeaders.isEmpty() ? "app.monitor.menu.why.incomplete"
                : x.webSocket() ? "app.monitor.menu.why.webSocket"
                : x.requestMissing() == null ? null : missingKey(x.requestMissing());
        menu.add(requestItem("app.monitor.menu.resend", "refresh-cw",
                why == null && !recording ? "app.monitor.menu.why.stopped" : why, () -> resend(x)));
        menu.add(requestItem("app.monitor.menu.edit", "pencil-line",
                why == null && !recording ? "app.monitor.menu.why.stopped" : why, () -> {
                    // The dialog shows what is sent, and its button is the consent: not asked about again.
                    Captured edited = EditRequestDialog.show(ctx, x);
                    if (edited != null) send(edited);
                }));
        menu.add(curlMenu(x, why));
        menu.addSeparator();
        menu.add(requestItem("app.monitor.menu.har.one", "file-down", null, () -> saveHar(List.of(x))));
        int listed = (int) visible.stream().filter(v -> !v.tunnel).count();
        menu.add(iconItem(ctx.m("app.monitor.menu.har.list", listed), "file-down", true,
                () -> saveHar(visible.stream().filter(v -> !v.tunnel).map(MonitorTab::captured).toList())));
    }

    /**
     * "Copy as cURL" with the forms to choose from: the shell on Windows, where Git Bash is common as
     * well, and for HTTPS whether curl checks the server's certificate. One form alone is a plain item.
     */
    private JMenuItem curlMenu(Captured x, String why) {
        String key = "app.monitor.menu.curl";
        if (why == null && CurlCommand.of(x, CurlCommand.Shell.BASH, null, null, true) == null) why = "app.monitor.menu.why.body";
        if (why != null) return requestItem(key, "copy", why, null);
        String ip = ForwardProxy.hostsIp(x.host());
        List<JMenuItem> forms = new ArrayList<>();
        for (CurlCommand.Shell shell : CurlCommand.Shell.values()) {
            if (shell == CurlCommand.Shell.POWERSHELL && !WINDOWS) continue;
            String name = shell == CurlCommand.Shell.POWERSHELL ? "PowerShell" : "bash";
            for (boolean verify : x.https() ? new boolean[]{true, false} : new boolean[]{true}) {
                String text = !x.https() ? name : ctx.m(verify ? "app.monitor.menu.curl.verify" : "app.monitor.menu.curl.insecure", name);
                forms.add(iconItem(text, "copy", true, () -> {
                    OeDialog.copy(CurlCommand.of(x, shell, ip, ProxyRuntime.caCert(), verify));
                    ctx.toast(ctx.m("app.monitor.curl.copied"));
                }));
            }
        }
        if (forms.size() == 1) {
            forms.get(0).setText(ctx.m(key));
            return forms.get(0);
        }
        JMenu menu = new JMenu(ctx.m(key));
        menu.setIcon(Ui.icon("copy", 14, Ui.BC700));
        menu.putClientProperty("FlatLaf.style", MENU_STYLE);
        forms.forEach(menu::add);
        return menu;
    }

    /** A menu item for a request: disabled with the reason after its text when {@code why} is set. */
    private JMenuItem requestItem(String key, String icon, String why, Runnable action) {
        String text = why == null ? ctx.m(key) : ctx.m("app.rewrite.menu.disabled", ctx.m(key), ctx.m(why));
        return iconItem(text, icon, why == null, action);
    }

    private static String missingKey(Captured.Missing why) {
        return why == Captured.Missing.TOO_LARGE ? "app.rewrite.menu.why.tooLarge" : "app.rewrite.menu.why.dropped";
    }

    private static Captured captured(Row r) {
        return new Captured(r.forward, r.method, sentUrl(r), List.copyOf(r.reqShown()),
                r.reqSent == null ? null : List.copyOf(r.reqHeaders), r.reqBody,
                Captured.missing(r.reqBody, r.reqHeaders, r.reqTooLarge, r.bodiesDropped),
                r.code, List.copyOf(r.resShown()), r.resBody,
                "HEAD".equals(r.method) || r.code != null && r.code == 304 ? null
                        : Captured.missing(r.resBody, r.resShown(), r.resTooLarge, r.bodiesDropped),
                r.mocked, r.reqTs, r.resTs, r.endTs);
    }

    /** Sends the request once more; the capture shows it as a new row. One that may change data is asked about. */
    private void resend(Captured x) {
        if (x.changesData() && !OeDialog.confirm(ctx, ctx.m("app.monitor.resend.title"),
                ctx.m("app.monitor.resend.confirm", x.method(), x.receivedUrl()))) return;
        send(x);
    }

    private void send(Captured x) {
        ctx.toast(ctx.m("app.monitor.resend.sent"));
        Thread.ofVirtual().name("resend").start(() -> {
            try {
                Resend.send(x);
            } catch (java.io.IOException | RuntimeException e) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                SwingUtilities.invokeLater(() -> ctx.toast(ctx.m("app.monitor.resend.failed", why)));
            }
        });
    }

    private void saveHar(List<Captured> entries) {
        if (!OeDialog.confirm(ctx, ctx.m("app.monitor.har.title"), ctx.m("app.monitor.har.confirm"))) return;
        java.nio.file.Path to = ItemFiles.target(ctx.frame(),
                "oehostsapp-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()), "har");
        if (to == null) return;
        // Up to the 96 MB of bodies the tab keeps: not on the event thread.
        Thread.ofVirtual().name("har").start(() -> {
            String done;
            try (java.io.OutputStream out = new java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(to))) {
                HarFile.write(entries, BuildInfo.version(), out);
                done = ctx.m("app.monitor.har.saved", entries.size());
            } catch (java.io.IOException | RuntimeException e) {
                done = ctx.m("app.monitor.har.failed");
            }
            String text = done;
            SwingUtilities.invokeLater(() -> ctx.toast(text));
        });
    }

    /** Starts a rule from a request in {@link RewriteWizard} and adds it to the rules at once. */
    private void newRule(RewriteWizard.Prefill prefill, Action first) {
        String rule = RewriteWizard.show(ctx, prefill, first);
        if (rule != null) rewrite.add(rule);
    }

    private JMenuItem menuItem(String text, boolean enabled, Runnable action) {
        return iconItem(text, "pencil-sparkles", enabled, action);
    }

    private static JMenuItem iconItem(String text, String icon, boolean enabled, Runnable action) {
        JMenuItem item = new JMenuItem(text, Ui.icon(icon, 14, enabled ? Ui.BC700 : Ui.NAV_ICON_DISABLED));
        item.putClientProperty("FlatLaf.style", MENU_STYLE);
        item.setEnabled(enabled);
        if (action != null) item.addActionListener(ev -> action.run());
        return item;
    }

    /** A captured body as text for a new rule, or (text null) the message key of why it cannot be. */
    private record Draft(String text, String why) {}

    private static Draft draft(byte[] body, List<String> headers, boolean tooLarge, boolean dropped) {
        if (tooLarge) return new Draft(null, "app.rewrite.menu.why.tooLarge");
        if (body == null || body.length == 0) {
            return new Draft(null, dropped ? "app.rewrite.menu.why.dropped" : "app.rewrite.menu.why.none");
        }
        if (body.length > Rewrite.MAX_DRAFT_BODY) return new Draft(null, "app.rewrite.menu.why.tooLarge");
        String text = ProxyMonitor.bodyText(body, headers);
        return text == null ? new Draft(null, "app.rewrite.menu.why.notText") : new Draft(text, null);
    }

    /** A menu item that needs a body: disabled with the reason after its text when {@code why} is set. */
    private JMenuItem bodyItem(String key, boolean ok, String why, Runnable action) {
        String text = ok && why != null ? ctx.m("app.rewrite.menu.disabled", ctx.m(key), ctx.m(why)) : ctx.m(key);
        return menuItem(text, ok && why == null, action);
    }

    private JComponent buildDetail() {
        JPanel p = new JPanel(new BorderLayout());
        p.setBackground(Color.WHITE);
        JPanel bar = new JPanel(new BorderLayout());
        bar.setOpaque(false);
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        left.setOpaque(false);
        for (int i = 0; i < TABS.length; i++) {
            left.add(tabButton(i));
            // Every panel has the same taller lines; headers and cookies, long lists of short lines,
            // also get a faint rule under each to keep the rows apart.
            JTextArea a = new RuledTextArea(i < RULED_TABS);
            a.setEditable(false);
            a.setBackground(Color.WHITE);
            a.setFont(Ui.mono(12f));
            a.setForeground(Ui.TEXT);
            a.setBorder(Ui.pad(10, 14, 10, 14));
            panels[i] = a;
            panelCards.add(i == REQUEST_TAB || i == RESPONSE_TAB ? withImage(i, Ui.plainScroll(a)) : Ui.plainScroll(a), TABS[i]);
        }
        bar.add(left, BorderLayout.WEST);
        alignBtn = Ui.iconButton("list-indent-increase", null, false, this::toggleAlign);
        sortBtn = Ui.iconButton("arrow-down-a-z", null, false, this::toggleSort);
        showSwitches();
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        right.setOpaque(false);
        right.add(alignBtn);
        right.add(sortBtn);
        bar.add(right, BorderLayout.EAST);
        JPanel tabsWrap = new JPanel(new BorderLayout());
        tabsWrap.setBackground(Color.WHITE);
        tabsWrap.setBorder(new CompoundBorder(new MatteBorder(0, 0, 1, 0, Ui.BORDER), Ui.pad(4, 8, 0, 8)));
        tabsWrap.add(bar);
        p.add(tabsWrap, BorderLayout.NORTH);
        p.add(panelCards, BorderLayout.CENTER);
        selectTab(0);
        return p;
    }

    /** A body tab: its text, or the picture when the body is one. */
    private JComponent withImage(int i, JComponent text) {
        JPanel picture = new JPanel(new BorderLayout(0, Ui.px(8)));
        picture.setBackground(Color.WHITE);
        picture.setBorder(Ui.pad(10, 14, 10, 14));
        imageInfo[i] = new JLabel();
        imageInfo[i].setForeground(Ui.MUTED);
        imageInfo[i].setFont(Ui.font(Font.PLAIN, 12f));
        imageViews[i] = new ImageView();
        picture.add(imageInfo[i], BorderLayout.NORTH);
        picture.add(imageViews[i], BorderLayout.CENTER);
        imageCards[i] = new JPanel(new CardLayout());
        imageCards[i].add(text, "text");
        imageCards[i].add(picture, "image");
        return imageCards[i];
    }

    /**
     * Shows tab {@code i}'s body as a picture when it is one, over the text {@link #setPanel} put
     * there; null goes back to the text. A refresh of the same row keeps the picture as it is.
     */
    private void showImage(int i, byte[] body, List<String> headers) {
        byte[] wanted = body != null && ImageBody.likely(body, headers) ? body : null;
        if (wanted == imageBodies[i]) return;
        imageBodies[i] = wanted;
        ((CardLayout) imageCards[i].getLayout()).show(imageCards[i], "text");
        imageViews[i].setImage(null);
        if (wanted == null) return;
        Thread.ofVirtual().name("image-body").start(() -> {
            ImageBody picture = ImageBody.read(wanted, headers);
            SwingUtilities.invokeLater(() -> {
                if (picture == null || imageBodies[i] != wanted) return; // another row was selected meanwhile
                imageInfo[i].setText(ctx.m(picture.animated() ? "app.monitor.image.animated" : "app.monitor.image.info", picture.format(),
                        String.valueOf(picture.image().getWidth()), String.valueOf(picture.image().getHeight()), Ui.byteSize(wanted.length)));
                imageViews[i].setImage(picture.image());
                ((CardLayout) imageCards[i].getLayout()).show(imageCards[i], "image");
            });
        });
    }

    private JLabel tabButton(int index) {
        JLabel l = new JLabel(ctx.m("monitor.tab." + TABS[index])) {
            @Override
            protected void paintComponent(Graphics g) {
                if (Boolean.TRUE.equals(getClientProperty("active"))) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(new Color(0xf5fbec));
                    g2.fillRoundRect(0, 0, getWidth(), getHeight() + Ui.px(8), Ui.px(12), Ui.px(12));
                    g2.setColor(Ui.BC300);
                    g2.fillRect(0, getHeight() - Ui.px(2), getWidth(), Ui.px(2));
                    g2.dispose();
                }
                super.paintComponent(g);
            }
        };
        l.setBorder(Ui.pad(7, 14, 7, 14));
        l.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        l.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mousePressed(java.awt.event.MouseEvent e) {
                selectTab(index);
            }
        });
        tabButtons.add(l);
        return l;
    }

    private void selectTab(int index) {
        if (sortBtn != null) {
            sortBtn.setVisible(index < SORTABLE_TABS);
            alignBtn.setVisible(index < SORTABLE_TABS);
        }
        for (int i = 0; i < tabButtons.size(); i++) {
            JLabel b = tabButtons.get(i);
            boolean a = i == index;
            b.putClientProperty("active", a);
            b.setFont(Ui.font(a ? Font.BOLD : Font.PLAIN, 12f));
            b.setForeground(a ? new Color(0x7ab848) : Ui.MUTED);
            b.repaint();
        }
        ((CardLayout) panelCards.getLayout()).show(panelCards, TABS[index]);
    }

    /** Navbar actions of the Network tab: start/stop capture, clear, and the SSL proxy's and Rewrite's switch and settings. */
    public JComponent navActions() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        p.setOpaque(false);
        recordBtn = Ui.navPairButton(null, this::toggleRecording);
        clearBtn = Ui.navPairButton(ctx.m("tooltip.clear"), this::clear);
        capturePair = Ui.navPair(recordBtn, clearBtn);
        showRecording(recordBtn);
        p.add(capturePair);
        // The "with content only" filter is hidden for now (the owner's decision: its meaning is
        // unclear); built but not added, so every row shows.
        filterBtn = Ui.navIconButton("list-filter", null, this::toggleFilter);
        showFilter();
        p.add(Box.createHorizontalStrut(Ui.px(20))); // sets the SSL proxy's group apart
        p.add(ssl.panel);
        p.add(Box.createHorizontalStrut(Ui.px(6)));
        p.add(rewrite.panel);
        p.add(Box.createHorizontalStrut(Ui.px(6)));
        p.add(blocking.panel);
        p.add(Box.createHorizontalStrut(Ui.px(20))); // and the search
        p.add(search.navGroup());
        // Only the search field narrows in a small window; the buttons keep their size.
        for (JComponent c : new JComponent[]{capturePair, ssl.panel, rewrite.panel, blocking.panel}) {
            c.setMinimumSize(c.getPreferredSize());
            c.setMaximumSize(c.getPreferredSize());
        }
        return p;
    }

    private void showRecording(JButton b) {
        String icon = recording ? "circle-stop" : "circle-play";
        // Like the SSL proxy's and Rewrite's groups: both halves brand green while on.
        Color color = recording ? Ui.BC700 : Ui.NAV_ICON;
        Color hover = recording ? Ui.BC700 : Ui.NAV_ICON_HOVER;
        b.setIcon(Ui.icon(icon, 15, color));
        b.setRolloverIcon(Ui.icon(icon, 15, hover));
        b.setDisabledIcon(Ui.icon(icon, 15, Ui.NAV_ICON_DISABLED));
        clearBtn.setIcon(Ui.icon("brush-cleaning", 15, color));
        clearBtn.setRolloverIcon(Ui.icon("brush-cleaning", 15, hover));
        b.setToolTipText(ctx.m(recording ? "app.monitor.stop" : "app.monitor.start"));
        capturePair.putClientProperty(Ui.NAV_ON, recording);
        capturePair.repaint();
    }

    private void startCapture() {
        monitor.start();
        forwardCapture = ForwardMonitor.start(incoming::add);
    }

    private void stopCapture() {
        monitor.stop();
        if (forwardCapture != null) forwardCapture.close();
        forwardCapture = null;
    }

    private void toggleRecording() {
        if (recording) {
            stopCapture();
            flushEvents(); // what happened until now
            recording = false;
            incoming.clear();
            endedDecrypted.clear();
            // Their ends will not be seen: no "connected" that would stay for good.
            for (Row r : rows) {
                if (r.live == null) continue;
                r.sent = r.live.sent();
                r.received = r.live.received();
                r.live = null;
                r.untracked = true;
            }
            if (!visible.isEmpty()) model.fireTableRowsUpdated(0, visible.size() - 1);
        } else {
            recording = true;
            startCapture();
        }
        showRecording(recordBtn);
        showCard();
    }

    private void toggleFilter() {
        contentOnly = !contentOnly;
        showFilter();
        refilter();
        showCard();
    }

    /**
     * Works out {@link #visible} again from every row, keeping the selected row selected while it
     * still shows. Rows that only came after the last ones are added as such, so the table does not
     * lose its selection or scroll position for that.
     */
    private void refilter() {
        List<Row> now = new ArrayList<>();
        for (Row r : rows) if (shows(r)) now.add(r);
        if (now.equals(visible)) return;
        int before = visible.size();
        if (now.size() > before && now.subList(0, before).equals(visible)) {
            visible.addAll(now.subList(before, now.size()));
            model.fireTableRowsInserted(before, visible.size() - 1);
            return;
        }
        int selected = table.getSelectedRow();
        Row keep = selected >= 0 && selected < visible.size() ? visible.get(selected) : null;
        visible.clear();
        visible.addAll(now);
        model.fireTableDataChanged();
        int again = keep == null ? -1 : visible.indexOf(keep);
        if (again >= 0) table.setRowSelectionInterval(again, again);
        else populate(-1);
    }

    private void showFilter() {
        Color c = contentOnly ? Ui.BC700 : Ui.NAV_ICON;
        filterBtn.setIcon(Ui.icon("list-filter", 15, c));
        filterBtn.setRolloverIcon(Ui.icon("list-filter", 15, contentOnly ? c : Ui.NAV_ICON_HOVER));
        filterBtn.putClientProperty(Ui.NAV_ON, contentOnly);
        filterBtn.setToolTipText(ctx.m(contentOnly ? "app.monitor.filter.content" : "app.monitor.filter.all"));
        filterBtn.repaint();
    }

    private boolean shows(Row r) {
        if (contentOnly && r.tunnel) return false;
        if (!searching()) return true;
        if (!r.ssl) return false;
        if (r.searchGen != searchGen) {
            r.searchHit = searchHit(r);
            r.searchGen = searchGen;
        }
        return r.searchHit;
    }

    private boolean searching() {
        return search.active();
    }

    // ── Search ──────────────────────────────────────────────────

    /** The search changed ({@link SearchConditions}): every SSL proxy row is matched again. */
    private void searched() {
        searchGen++;
        searchTooSlow = false;
        refilter();
        showCard();
        showSearchResult();
    }

    /** The strip's count: the rows that match. */
    private void showSearchResult() {
        search.showResult(visible.size(), searchTooSlow);
    }

    private int sslRows() {
        int ssl = 0;
        for (Row r : rows) if (r.ssl) ssl++;
        return ssl;
    }

    /** The search and what it finds now, for the MCP tools (see {@link tricatch.oehostsapp.mcp.AppControl#search}). */
    tricatch.oehostsapp.mcp.AppControl.Search searchState() {
        SearchConditions.State s = search.state();
        boolean on = search.active();
        return new tricatch.oehostsapp.mcp.AppControl.Search(s.all(), s.kept(), s.typing(), s.historyId(),
                on ? visible.size() : -1, sslRows(), on && searchTooSlow);
    }

    /** Replaces the search (the MCP tools); see {@link SearchConditions#replace}. */
    void setSearch(List<tricatch.oehostsapp.store.Settings.SearchCondition> conditions, boolean all, String historyId) {
        search.replace(conditions, all, historyId);
    }

    /**
     * Whether a row of the SSL proxy passes the conditions, all of them or one of them; a condition
     * that takes too long to search does not match.
     */
    private boolean searchHit(Row r) {
        boolean all = search.matchAll();
        for (SearchConditions.Condition c : search.conditions()) {
            if (conditionHit(r, c) != all) return !all;
        }
        return all;
    }

    private boolean conditionHit(Row r, SearchConditions.Condition c) {
        long deadline = System.nanoTime() + SEARCH_ROW_NANOS;
        TextFilter f = c.filter();
        try {
            return switch (c.where()) {
                case SearchConditions.REQUEST -> sideHit(r, f, true, deadline);
                case SearchConditions.RESPONSE -> sideHit(r, f, false, deadline);
                case SearchConditions.ANY -> f.find(url(r), deadline) || sideHit(r, f, true, deadline) || sideHit(r, f, false, deadline);
                default -> f.find(url(r), deadline);
            };
        } catch (TextFilter.TooSlow e) {
            searchTooSlow = true;
            return false;
        }
    }

    /**
     * Whether the search is in one side of the exchange: its headers (as sent and, where Rewrite
     * changed them, as received), its body (decompressed, text only) and the WebSocket frames that
     * side sent.
     */
    private boolean sideHit(Row r, TextFilter f, boolean request, long deadline) {
        List<String> shown = request ? r.reqShown() : r.resShown();
        List<String> original = request ? (r.reqSent != null ? r.reqHeaders : null) : (r.resSent != null ? r.resHeaders : null);
        if (f.find(String.join("\n", shown), deadline)) return true;
        if (original != null && f.find(String.join("\n", original), deadline)) return true;
        if (f.find(ProxyMonitor.bodyText(request ? r.reqBody : r.resBody, shown), deadline)) return true;
        for (int i = 0; i < r.ws.texts().size(); i++) {
            if (r.ws.sent(i) == request && f.find(r.ws.texts().get(i), deadline)) return true;
        }
        return false;
    }

    /** Starts or stops the capture as the navbar button does (the AI tools); nothing when already so. */
    void setCapturing(boolean on) {
        if (on != recording) toggleRecording();
    }

    /** Clears the rows as the navbar button does (the AI tools). */
    void clearRows() {
        clear();
    }

    private void clear() {
        clearedAt = System.currentTimeMillis();
        incoming.clear();
        endedDecrypted.clear();
        rows.clear();
        visible.clear();
        byRid.clear();
        searchTooSlow = false;
        showSearchResult();
        bodyBytes = 0;
        contentRows = tunnelRows = 0;
        model.fireTableDataChanged();
        populate(-1);
        showCard();
    }

    /** Called when the monitor tab is shown or hidden. */
    void setVisibleTab(boolean v) {
        if (v) {
            ssl.refresh(); // the CA may have been registered since
            rewrite.refresh(); // and the SSL proxy's domains or the vhosts changed
        }
    }

    private void showCard() {
        emptyText.setText(ctx.m(!recording ? "app.monitor.empty.stopped"
                : rows.isEmpty() ? "app.monitor.empty"
                : searching() ? "app.monitor.search.none" : "app.monitor.empty.filtered"));
        ((CardLayout) tableCards.getLayout()).show(tableCards, visible.isEmpty() ? "empty" : "table");
    }

    void dispose() {
        Traffic.clearSource(trafficSource);
        flushTimer.stop();
        liveTimer.stop();
        search.stop();
        stopCapture();
        incoming.clear();
    }

    /**
     * A copy of every row for the MCP traffic tools, oldest first, after working off what is queued.
     * Runs on the event thread ({@link Traffic#snapshot}); the bodies are shared, never copied (a row
     * replaces its arrays, it never writes into them).
     */
    private Traffic.Snapshot trafficSnapshot() {
        flushEvents();
        List<Traffic.Entry> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            out.add(new Traffic.Entry(r.rid, !r.forward, r.tunnel, r.decryptedWithoutRequest,
                    r.reqTs, r.resTs, r.endTs, r.method, r.host, r.path, url(r), r.client, r.code,
                    r.failure == null ? null : r.failure.name().toLowerCase(java.util.Locale.ROOT),
                    List.copyOf(r.reqShown()), List.copyOf(r.resShown()), r.reqBody, r.resBody,
                    r.reqTooLarge, r.resTooLarge, r.bodiesDropped, r.sent(), r.received(), List.copyOf(r.ws.texts()),
                    r.rewritten() ? new Traffic.Rewritten(List.copyOf(r.rewriteRules), r.rewriteNote, r.mocked,
                            r.reqSent == null || r.reqHeaders == null ? null : List.copyOf(r.reqHeaders),
                            r.resSent == null || r.resHeaders == null ? null : List.copyOf(r.resHeaders)) : null));
        }
        return new Traffic.Snapshot(recording, out);
    }

    // ── Events ──────────────────────────────────────────────────

    /** Works off what both monitors reported since the last time, as one change of the table. */
    private void flushEvents() {
        if (!recording || incoming.isEmpty() && endedDecrypted.isEmpty()) return;
        Set<Row> changed = new HashSet<>();
        List<Row> added = new ArrayList<>();
        // Only what is there now: a busy proxy must not keep this loop, and the event thread, forever.
        for (int n = incoming.size(); n > 0; n--) {
            Object o = incoming.poll();
            if (o instanceof ProxyMonitor.Event e) {
                applyProxy(e, changed, added);
            } else if (o instanceof ForwardMonitor.Exchange x) {
                if (x.startedAt() < clearedAt) continue; // of a row that was cleared
                if (x.endsAtReverseProxy()) {
                    if (x.ended()) endedDecrypted.add(new Ended(x, System.currentTimeMillis() + DECRYPTED_GRACE_MS));
                } else {
                    applyForward(x, changed, added);
                }
            }
        }
        long now = System.currentTimeMillis();
        endedDecrypted.removeIf(d -> {
            if (d.due() > now) return false;
            ForwardMonitor.Exchange x = d.tunnel();
            if (decrypted.leftNoRequest(x.host(), x.startedAt(), x.sent())) {
                Row r = applyForward(x, changed, added);
                r.decryptedWithoutRequest = true;
                r.ssl = SslProxy.decrypts(x.host());
            }
            return true;
        });
        if (changed.isEmpty()) return;

        // Follows the new rows while the list is scrolled to its end, with a row selected or not;
        // scrolled up (to read an older row), it stays where it is.
        boolean follow = atEnd();
        if (searching()) {
            // A changed row may pass the search now (its body came) or no longer: all of them again.
            for (Row r : changed) r.searchGen = -1;
            trimRows();
            trimBodies();
            refilter();
            showSearchResult();
        } else {
            int firstNew = visible.size();
            for (Row r : added) if (shows(r)) visible.add(r);
            if (visible.size() > firstNew) model.fireTableRowsInserted(firstNew, visible.size() - 1);
            trimRows();
            trimBodies();
        }
        // Repaints what is on screen, whatever the size of the batch.
        if (!visible.isEmpty()) model.fireTableRowsUpdated(0, visible.size() - 1);
        showCard();
        if (follow && !added.isEmpty() && !visible.isEmpty()) table.scrollRectToVisible(table.getCellRect(visible.size() - 1, 0, true));
        int selected = table.getSelectedRow();
        if (selected >= 0 && selected < visible.size() && changed.contains(visible.get(selected))) populate(selected);
    }

    /** Whether the table's last row is in view (or every row fits). */
    private boolean atEnd() {
        if (!(table.getParent() instanceof JViewport vp)) return true;
        Rectangle view = vp.getViewRect();
        return view.y + view.height >= table.getHeight() - table.getRowHeight();
    }

    private void repaintLive() {
        if (!isShowing()) return;
        for (Row r : visible) {
            if (r.live != null) {
                table.repaint();
                return;
            }
        }
    }

    private Row row(String rid, long at, boolean tunnel, List<Row> added) {
        Row r = byRid.get(rid);
        if (r != null) return r;
        r = new Row(rid);
        r.reqTs = at;
        r.tunnel = tunnel;
        if (tunnel) tunnelRows++;
        else contentRows++;
        byRid.put(rid, r);
        rows.add(r);
        added.add(r);
        return r;
    }

    private void applyProxy(ProxyMonitor.Event e, Set<Row> changed, List<Row> added) {
        Row r = row(e.rid(), e.timestamp(), false, added);
        changed.add(r);
        switch (e.type()) {
            case REQ_HEADER -> {
                r.reqTs = e.timestamp();
                r.reqHeaders = e.headers();
                parseRequestLine(r);
                // Decided when it came: the SSL proxy's domains may change later.
                r.ssl = SslProxy.decrypts(r.host);
                decrypted.saw(ProxyMonitor.header(e.headers(), "Host"), e.timestamp());
            }
            case RES_HEADER -> {
                r.resTs = e.timestamp();
                r.resHeaders = e.headers();
                // Events arrive in any order: a status Rewrite sent wins over the upstream's.
                if (r.resSent == null) r.code = statusCode(e.headers(), r.code);
            }
            case REQ_REWRITE -> {
                r.reqSent = e.headers();
                if (e.note() != null) r.rewriteNote = e.note();
                r.rewriteRules.addAll(e.rules());
            }
            case RES_REWRITE -> {
                r.resSent = e.headers();
                r.code = statusCode(e.headers(), r.code);
                r.rewriteRules.addAll(e.rules());
                if (e.note() != null) r.rewriteNote = e.note();
                if (e.mocked()) {
                    // No upstream response: the answer is the one Rewrite made.
                    r.mocked = true;
                    if (r.resTs == 0) r.resTs = e.timestamp();
                }
            }
            case REQ_BODY -> {
                r.reqTooLarge = ProxyMonitor.isTooLargeNotice(e.body());
                setBodies(r, r.reqTooLarge ? null : e.body(), r.resBody);
            }
            case RES_BODY -> {
                r.resTooLarge = ProxyMonitor.isTooLargeNotice(e.body());
                setBodies(r, r.reqBody, r.resTooLarge ? null : e.body());
            }
            case WS_FRAME -> {
                String text = e.body() == null ? "" : new String(e.body(), StandardCharsets.UTF_8);
                boolean binary = e.opcode() != null && e.opcode() == 2;
                long before = r.ws.bytes();
                r.ws.add(TIME.format(new Date(e.timestamp())) + "  " + ("REQ".equals(e.wsDirection()) ? "→" : "←")
                        + "  " + (binary ? ctx.m("app.monitor.binary.body", e.body() == null ? 0 : e.body().length) : text), "REQ".equals(e.wsDirection()));
                bodyBytes += r.ws.bytes() - before;
            }
        }
    }

    /** The status code of a status line's headers, or {@code fallback}. */
    private static Integer statusCode(List<String> headers, Integer fallback) {
        String[] p = headers.isEmpty() ? new String[0] : headers.get(0).split(" ");
        try {
            return p.length >= 2 ? Integer.valueOf(p[1]) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private Row applyForward(ForwardMonitor.Exchange x, Set<Row> changed, List<Row> added) {
        Row r = row(x.id(), x.startedAt(), x.tunnel(), added);
        changed.add(r);
        boolean ended = x.ended();
        r.forward = true;
        r.method = x.method();
        r.port = x.port();
        String host = x.host().indexOf(':') >= 0 ? "[" + x.host() + "]" : x.host();
        // Port 80 is implied; a tunnel's port is its path.
        r.host = x.tunnel() ? x.host() : x.port() == 80 ? host : host + ":" + x.port();
        r.path = x.path();
        r.url = x.url();
        r.client = x.client();
        r.reqHeaders = x.requestHeaders();
        r.resHeaders = x.responseHeaders();
        r.resTs = x.answeredAt();
        r.endTs = x.endedAt();
        r.code = x.status();
        r.failure = x.failure();
        r.reqTooLarge = x.requestBodyTooLarge();
        r.resTooLarge = x.responseBodyTooLarge();
        r.sent = x.sent();
        r.received = x.received();
        r.live = ended ? null : x;
        setBodies(r, x.requestBody(), x.responseBody());
        return r;
    }

    private void setBodies(Row r, byte[] req, byte[] res) {
        if (r.bodiesDropped) return;
        r.reqBody = req;
        r.resBody = res;
        long n = (req == null ? 0 : req.length) + (long) (res == null ? 0 : res.length);
        bodyBytes += n - r.bodyBytes;
        r.bodyBytes = n;
    }

    private void trimRows() {
        while (contentRows > MAX_ROWS || tunnelRows > MAX_ROWS) {
            boolean tunnel = tunnelRows > MAX_ROWS;
            int i = 0;
            while (rows.get(i).tunnel != tunnel) i++;
            Row r = rows.remove(i);
            byRid.remove(r.rid);
            bodyBytes -= r.bodyBytes + r.ws.bytes();
            if (tunnel) tunnelRows--;
            else contentRows--;
            int at = visible.indexOf(r);
            if (at >= 0) {
                visible.remove(at);
                model.fireTableRowsDeleted(at, at);
            }
        }
    }

    private void trimBodies() {
        if (bodyBytes <= MAX_BODY_BYTES) return;
        for (Row r : rows) {
            bodyBytes -= r.bodyBytes + r.ws.bytes();
            r.ws.dropAll();
            if (r.bodyBytes > 0) {
                r.bodyBytes = 0;
                r.reqBody = r.resBody = null;
                r.bodiesDropped = true;
            }
            if (bodyBytes <= MAX_BODY_BYTES) return;
        }
    }

    private static void parseRequestLine(Row r) {
        if (!r.reqHeaders.isEmpty()) {
            String[] p = r.reqHeaders.get(0).split(" ");
            if (p.length >= 2) {
                r.method = p[0];
                r.path = p[1];
            }
        }
        String host = ProxyMonitor.header(r.reqHeaders, "Host");
        if (host != null) r.host = host;
    }

    // ── Detail ──────────────────────────────────────────────────

    private void toggleSort() {
        sortByName = !sortByName;
        switched();
    }

    private void toggleAlign() {
        alignValues = !alignValues;
        switched();
    }

    /** Shows and saves the switches' new state, and redraws the details with it. */
    private void switched() {
        boolean sort = sortByName, align = alignValues;
        ctx.saveSettings(st -> {
            st.monitor.sortByName = sort;
            st.monitor.alignValues = align;
        });
        showSwitches();
        populate(shownIndex);
    }

    private void showSwitches() {
        showSwitch(sortBtn, "arrow-down-a-z", sortByName, "app.monitor.sort");
        showSwitch(alignBtn, "list-indent-increase", alignValues, "app.monitor.align");
    }

    /** A detail switch: green while on, the usual gray while off; the tooltip says which and what a click does. */
    private void showSwitch(JButton b, String icon, boolean on, String key) {
        Color c = on ? Ui.BC700 : Ui.ICON;
        b.setIcon(Ui.icon(icon, 15, c));
        b.setRolloverIcon(Ui.icon(icon, 16, on ? c : new Color(0, 0, 0, 178)));
        b.setToolTipText(ctx.m(key + (on ? ".on" : ".off")));
        b.repaint();
    }

    /** {@code Name: value} lines as they are, or with the values in one column while {@link #alignValues} is on. */
    private static List<String> laidOut(List<String> lines) {
        return alignValues ? alignAfterName(lines) : lines;
    }

    /**
     * {@code Name: value} lines as {@code Name<padding> : value}: every name padded to the longest, so
     * the colons and the values each line up (as the cookies tab shows them). A line without a colon
     * stays as it is.
     */
    static List<String> alignAfterName(List<String> lines) {
        int width = 0;
        for (String l : lines) width = Math.max(width, l.indexOf(':'));
        List<String> out = new ArrayList<>(lines.size());
        for (String l : lines) {
            int c = l.indexOf(':');
            out.add(c <= 0 ? l : l.substring(0, c) + " ".repeat(width - c) + " : " + l.substring(c + 1).strip());
        }
        return out;
    }

    /**
     * {@code lines} as they are, or by name ({@code Name: value} headers, {@code name=value} cookies;
     * case-insensitive, the same name keeping its order) while {@link #sortByName} is on.
     */
    private static List<String> ordered(List<String> lines) {
        return sortByName ? byName(lines) : lines;
    }

    /** {@code lines} sorted by their name part (before the first {@code :} or {@code =}), case-insensitively and stably. */
    static List<String> byName(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        out.sort(java.util.Comparator.comparing(MonitorTab::sortName, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    private static String sortName(String line) {
        int end = line.length();
        int colon = line.indexOf(':'), eq = line.indexOf('=');
        if (colon >= 0) end = colon;
        if (eq >= 0 && eq < end) end = eq;
        return line.substring(0, end).strip();
    }

    private void populate(int index) {
        shownIndex = index;
        String empty = ctx.m("monitor.detail.empty");
        if (index < 0 || index >= visible.size()) {
            for (int i = 0; i < TABS.length; i++) setPanel(i, empty, true);
            showImage(REQUEST_TAB, null, null);
            showImage(RESPONSE_TAB, null, null);
            return;
        }
        Row x = visible.get(index);
        String note = !x.tunnel ? null
                : ctx.m(x.failure != null || x.code != null ? "app.monitor.tunnel.failed"
                : x.decryptedWithoutRequest ? "app.monitor.tunnel.norequest" : "app.monitor.tunnel.note");
        StringBuilder h = new StringBuilder();
        h.append(ctx.m("monitor.detail.section.general")).append('\n')
                .append("  ").append(ctx.m("monitor.detail.label.request.id")).append(": ").append(x.rid).append('\n')
                .append("  ").append(ctx.m("monitor.detail.label.request.url")).append(": ").append(url(x)).append('\n')
                .append("  ").append(ctx.m("monitor.detail.label.request.method")).append(": ").append(x.method).append('\n')
                .append("  ").append(ctx.m("monitor.detail.label.status.code")).append(": ").append(x.code == null ? "-" : x.code).append('\n');
        if (x.forward) {
            field(h, "app.monitor.detail.client", x.client);
            if (x.failure != null) field(h, "app.monitor.detail.failure", failureText(x.failure));
            if (x.tunnel) {
                field(h, "app.monitor.detail.sent", Ui.byteSize(x.sent()));
                field(h, "app.monitor.detail.received", Ui.byteSize(x.received()));
            }
        }
        if (x.rewritten()) {
            field(h, "app.monitor.detail.rewrite", String.join(", ", x.rewriteRules));
            if (!sentUrl(x).equals(url(x))) field(h, "app.monitor.detail.rewrite.url", sentUrl(x));
            if (x.mocked) field(h, "app.monitor.detail.rewrite.mock", ctx.m("app.monitor.detail.rewrite.mock.value"));
            if (x.rewriteNote != null) field(h, "app.monitor.detail.rewrite.note", ctx.m("app.rewrite.note." + x.rewriteNote));
        }
        if (note != null) h.append('\n').append(note).append('\n');
        headerSection(h, "monitor.detail.request.headers", x.reqShown());
        if (x.reqSent != null) headerSection(h, "app.monitor.detail.request.headers.original", x.reqHeaders);
        headerSection(h, "monitor.detail.response.headers", x.resShown());
        if (x.resSent != null) headerSection(h, "app.monitor.detail.response.headers.original", x.resHeaders);
        setPanel(0, h.toString(), false);

        StringBuilder c = new StringBuilder();
        String cookie = ProxyMonitor.header(x.reqShown(), "Cookie");
        if (cookie != null) {
            c.append(ctx.m("monitor.detail.request.cookies")).append('\n');
            List<String> pairs = new ArrayList<>();
            for (String kv : cookie.split(";")) pairs.add(kv.strip());
            int width = 0;
            if (alignValues) for (String kv : pairs) width = Math.max(width, kv.split("=", 2)[0].length());
            for (String kv : ordered(pairs)) {
                String[] p = kv.split("=", 2);
                String name = alignValues ? p[0] + " ".repeat(width - p[0].length()) : p[0];
                c.append("  ").append(name).append(" : ").append(p.length > 1 ? p[1] : "").append('\n');
            }
        }
        List<String> setCookies = new ArrayList<>();
        List<String> resShown = x.resShown();
        for (int i = 1; i < resShown.size(); i++) {
            String l = resShown.get(i);
            if (l.regionMatches(true, 0, "Set-Cookie:", 0, 11)) setCookies.add(l.substring(11).strip());
        }
        if (!setCookies.isEmpty()) {
            c.append(c.length() > 0 ? "\n" : "").append(ctx.m("monitor.detail.response.set.cookie")).append('\n');
            for (String l : ordered(setCookies)) c.append("  ").append(l).append('\n');
        }
        setPanel(1, c.length() > 0 ? c.toString() : ctx.m("monitor.detail.no.cookies"), c.length() == 0);

        if (note != null) {
            setPanel(2, note, true);
            setPanel(3, note, true);
            showImage(REQUEST_TAB, null, null);
            showImage(RESPONSE_TAB, null, null);
        } else {
            String req = body(x.reqBody, x.reqShown());
            if (req == null) req = missingBody(x, x.reqTooLarge);
            if (req == null) req = queryString(x.path);
            setPanel(2, req != null ? req : ctx.m("monitor.detail.no.payload"), req == null);
            showImage(REQUEST_TAB, x.reqBody, x.reqShown());
            String res = body(x.resBody, x.resShown());
            if (res == null) res = missingBody(x, x.resTooLarge);
            setPanel(3, res != null ? res : ctx.m("monitor.detail.no.response"), res == null);
            showImage(RESPONSE_TAB, x.resBody, x.resShown());
        }
        String dropped = x.ws.dropped() == 0 ? "" : ctx.m("app.monitor.ws.dropped", x.ws.dropped()) + "\n";
        String frames = dropped + String.join("\n", x.ws.texts());
        setPanel(4, frames.isEmpty() ? ctx.m("monitor.detail.ws.empty") : frames, frames.isEmpty());
    }

    /** Body for display: pretty text, a "N bytes (binary)" note, or null when there is none. */
    /** A body for display; the sort and align switches apply where it has names (form, JSON). */
    private String body(byte[] body, List<String> headers) {
        if (body == null || body.length == 0) return null;
        String text = ProxyMonitor.bodyText(body, headers);
        if (text != null) return pretty(text);
        // Seen only when the picture cannot be shown (AVIF, damaged, too large).
        return ctx.m(ImageBody.likely(body, headers) ? "app.monitor.image.unreadable" : "app.monitor.binary.body", body.length);
    }

    /** A titled list of header lines (the first, the request or status line, left out). */
    private void headerSection(StringBuilder to, String titleKey, List<String> lines) {
        to.append('\n').append(ctx.m(titleKey)).append('\n');
        for (String l : laidOut(ordered(lines.subList(Math.min(1, lines.size()), lines.size())))) {
            to.append("  ").append(l).append('\n');
        }
    }

    private void field(StringBuilder to, String key, String value) {
        to.append("  ").append(ctx.m(key)).append(": ").append(value).append('\n');
    }

    private String missingBody(Row x, boolean tooLarge) {
        if (tooLarge) return ctx.m("app.monitor.body.toolarge", ForwardMonitor.BODY_LIMIT / 1024 / 1024);
        return x.bodiesDropped ? ctx.m("app.monitor.body.dropped") : null;
    }

    private String failureText(ForwardMonitor.Failure f) {
        return ctx.m(switch (f) {
            case DNS -> "app.monitor.failure.dns";
            case CONNECT -> "app.monitor.failure.connect";
            case TIMEOUT -> "app.monitor.failure.timeout";
            case BLOCKED -> "app.monitor.failure.blocked";
        });
    }

    /** The request's URL: as the proxy service was given it, or https for the reverse proxy's. */
    private static String url(Row x) {
        return x.forward ? x.url : "https://" + x.host + x.path;
    }

    /** {@link #url} as it went upstream: with the path and query Rewrite sent. */
    private static String sentUrl(Row x) {
        String[] line = x.forward || x.reqSent == null || x.reqSent.isEmpty() ? new String[0] : x.reqSent.get(0).split(" ", 3);
        return line.length == 3 ? "https://" + x.host + line[1] : url(x);
    }

    private void setPanel(int i, String text, boolean empty) {
        // A batch repopulates the selected row: the same text keeps its scroll position and selection.
        if (text.equals(panels[i].getText())) return;
        panels[i].setFont(empty ? Ui.font(Font.PLAIN, 12.5f) : Ui.mono(12f));
        panels[i].setForeground(empty ? Ui.MUTED : Ui.TEXT);
        panels[i].setText(text);
        panels[i].setCaretPosition(0);
        if (panels[i] instanceof RuledTextArea r) r.setRuled(!empty);
    }

    /** The query parameters of the request tab (shown when there is no body). */
    private static String queryString(String path) {
        int q = path.indexOf('?');
        if (q < 0) return null;
        return form(path.substring(q + 1));
    }

    /**
     * {@code a=1&b=2} as {@code name = value} lines, decoded; by name while {@link #sortByName} is on
     * and with the {@code =} lined up while {@link #alignValues} is on.
     */
    static String form(String s) {
        List<String[]> pairs = new ArrayList<>();
        for (String kv : s.split("&")) {
            String[] p = kv.split("=", 2);
            try {
                pairs.add(new String[]{URLDecoder.decode(p[0], StandardCharsets.UTF_8),
                        p.length > 1 ? URLDecoder.decode(p[1], StandardCharsets.UTF_8) : ""});
            } catch (IllegalArgumentException e) {
                pairs.add(new String[]{kv});
            }
        }
        if (sortByName) pairs.sort(java.util.Comparator.comparing(p -> p[0], String.CASE_INSENSITIVE_ORDER));
        int width = 0;
        if (alignValues) for (String[] p : pairs) if (p.length == 2) width = Math.max(width, p[0].length());
        StringBuilder b = new StringBuilder();
        for (String[] p : pairs) {
            if (p.length == 1) b.append(p[0]);
            else b.append(p[0]).append(" ".repeat(Math.max(0, width - p[0].length()))).append(" = ").append(p[1]);
            b.append('\n');
        }
        return b.toString();
    }

    private static String pretty(String body) {
        String t = body.strip();
        if (t.startsWith("{") || t.startsWith("[")) {
            try {
                JsonNode n = Store.MAPPER.readTree(t);
                if (sortByName) sortKeys(n);
                // The pretty printer ends lines with the platform's separator (CR LF on Windows).
                String out = Store.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(n).replace("\r\n", "\n");
                return alignValues ? alignJsonKeys(out) : out;
            } catch (Exception ignored) {
                return body;
            }
        }
        if (t.contains("=") && !t.contains(" ") && !t.contains("\n")) return form(t);
        return body;
    }

    /** Orders every object's members by name (case-insensitive), at every depth; arrays keep their order. */
    static void sortKeys(JsonNode n) {
        if (n instanceof com.fasterxml.jackson.databind.node.ObjectNode o) {
            List<Map.Entry<String, JsonNode>> members = new ArrayList<>(o.properties());
            members.sort(java.util.Comparator.comparing(Map.Entry::getKey, String.CASE_INSENSITIVE_ORDER));
            o.removeAll();
            for (Map.Entry<String, JsonNode> e : members) {
                sortKeys(e.getValue());
                o.set(e.getKey(), e.getValue());
            }
        } else if (n.isArray()) {
            for (JsonNode c : n) sortKeys(c);
        }
    }

    private static final java.util.regex.Pattern JSON_MEMBER =
            java.util.regex.Pattern.compile("^( *)(\"(?:[^\"\\\\]|\\\\.)*\") : (.*)$");

    /**
     * Pretty-printed JSON ({@code "key" : value} lines) with the keys of each object padded to its
     * longest, so the colons of one object line up; nested objects line up on their own.
     */
    static String alignJsonKeys(String json) {
        String[] lines = json.split("\n", -1);
        Map<Integer, List<Integer>> open = new HashMap<>();
        for (int i = 0; i < lines.length; i++) {
            int indent = 0;
            while (indent < lines[i].length() && lines[i].charAt(indent) == ' ') indent++;
            final int at = indent;
            // A line less indented than an object's members ends that object.
            open.keySet().removeIf(k -> {
                if (k <= at) return false;
                padKeys(lines, open.get(k));
                return true;
            });
            if (JSON_MEMBER.matcher(lines[i]).matches()) open.computeIfAbsent(at, k -> new ArrayList<>()).add(i);
        }
        for (List<Integer> group : open.values()) padKeys(lines, group);
        return String.join("\n", lines);
    }

    private static void padKeys(String[] lines, List<Integer> group) {
        int width = 0;
        for (int i : group) {
            java.util.regex.Matcher m = JSON_MEMBER.matcher(lines[i]);
            if (m.matches()) width = Math.max(width, m.group(2).length());
        }
        for (int i : group) {
            java.util.regex.Matcher m = JSON_MEMBER.matcher(lines[i]);
            if (m.matches()) lines[i] = m.group(1) + m.group(2) + " ".repeat(width - m.group(2).length()) + " : " + m.group(3);
        }
    }

    // ── Table model ─────────────────────────────────────────────

    private final class Model extends AbstractTableModel {
        @Override
        public int getRowCount() {
            return visible.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int c) {
            return ctx.m("monitor.col." + COLUMNS[c]);
        }

        @Override
        public Class<?> getColumnClass(int c) {
            return c == CODE ? Integer.class : Object.class;
        }

        @Override
        public Object getValueAt(int r, int c) {
            Row x = visible.get(r);
            return switch (c) {
                case METHOD -> x.method;
                case HOST -> x.host;
                case PROTOCOL -> protocol(x);
                case PATH -> x.path;
                case START -> TIME.format(new Date(x.reqTs));
                case DURATION -> duration(x);
                case CODE -> x.code == null && x.forward && (x.tunnel || x.endTs > 0) ? "-" : x.code;
                default -> size(x);
            };
        }
    }

    /** The tooltip of a row a Mock rule answered: its URL, {@code what} that means, and the rules. */
    static String mockTip(String url, String what, java.util.Collection<String> rules) {
        return "<html>" + Ui.esc(url) + "<br>" + Ui.esc(what) + "<br>Rewrite: " + Ui.esc(String.join(", ", rules)) + "</html>";
    }

    /** HTTPS, HTTP, WSS or WS; "-" for a tunnel, whose content nobody saw (port 443 alone proves nothing). */
    private static String protocol(Row x) {
        if (x.tunnel) return "-";
        boolean secure = url(x).regionMatches(true, 0, "https:", 0, 6);
        if ("websocket".equalsIgnoreCase(ProxyMonitor.header(x.reqHeaders, "Upgrade"))) return secure ? "WSS" : "WS";
        return secure ? "HTTPS" : "HTTP";
    }

    /** Until the response started; for a tunnel, how long it was open. */
    private String duration(Row x) {
        if (x.untracked && (x.tunnel || x.resTs == 0)) return "-";
        if (x.tunnel) {
            if (x.endTs == 0) return ctx.m("app.monitor.tunnel.open");
            long ms = Math.max(0, x.endTs - x.reqTs);
            return ms < 10_000 ? ms + " ms" : ms / 1000 + " s";
        }
        if (x.resTs > 0) return Math.max(0, x.resTs - x.reqTs) + " ms";
        return x.endTs > 0 ? "-" : "…";
    }

    private static String size(Row x) {
        long n;
        if (x.forward) {
            if (x.tunnel && x.code != null) return "-"; // it never was a tunnel
            n = x.tunnel ? x.sent() + x.received() : x.received();
        } else if (x.resBody != null) n = x.resBody.length;
        else {
            String len = ProxyMonitor.header(x.resHeaders, "Content-Length");
            if (len == null) return "";
            try {
                n = Long.parseLong(len);
            } catch (NumberFormatException e) {
                return "";
            }
        }
        return Ui.byteSize(n);
    }
}
