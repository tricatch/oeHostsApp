package tricatch.oehostsapp.ui;

import tricatch.oe.proxy.rewrite.RewriteProblem;
import tricatch.oe.proxy.rewrite.RewriteRules;
import tricatch.oehostsapp.proxy.NewRewriteRule;
import tricatch.oehostsapp.proxy.NewRewriteRule.Action;
import tricatch.oehostsapp.proxy.NewRewriteRule.Body;
import tricatch.oehostsapp.proxy.NewRewriteRule.Header;
import tricatch.oehostsapp.proxy.NewRewriteRule.Replace;
import tricatch.oehostsapp.proxy.NewRewriteRule.Side;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/**
 * Rewrite → Add rule, a dialog that writes one new rule from a form, for those who do not want to
 * write the YAML: what it matches (host, path, method), the one thing it does, and a name. It only
 * makes the text ({@link NewRewriteRule}); the caller appends it to the stored rules, which puts it
 * in force at once. The form is checked with oe-proxy's own check on that text, its problems
 * reworded for the form ({@code app.rewrite.wizard.error.<code>}), so it refuses exactly what the
 * rules editor refuses. It only makes new rules, each doing one thing (the owner's decisions).
 */
final class RewriteWizard {

    private static final int BODY_WIDTH = 680;
    /** What the dialog's header and footer and the OS's bars need besides the body. */
    private static final int CHROME = 150;
    private static final int LABEL_WIDTH = 72;
    /** oe-proxy's problems of the fields above the name, reported before it. */
    private static final java.util.Set<String> TARGET_PROBLEMS = java.util.Set.of(
            RewriteRules.P_HOST_INVALID, RewriteRules.P_HOST_REQUIRED, RewriteRules.P_PATH_INVALID, RewriteRules.P_METHOD_INVALID);
    private static final String[] METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"};

    /**
     * What a captured request fills in; every part may be null. {@code status} and
     * {@code contentType} are of the captured response, for a Mock made from it.
     */
    record Prefill(String method, String host, String path, String responseBody, String requestBody,
                   Integer status, String contentType) {
        Prefill(String method, String host, String path) {
            this(method, host, path, null, null, null, null);
        }
    }

    private final AppContext ctx;
    private final OeDialog dialog;
    private final JTextField host = field();
    private final JTextField path = field();
    private final JRadioButton pathExact;
    private final JRadioButton pathBelow;
    private final JRadioButton methodAny;
    private final JRadioButton methodOne;
    private final JComboBox<String> method = Ui.combo();
    private final Cards cards = new Cards();
    private final ButtonGroup actions = new ButtonGroup();
    private Action action = Action.RESPONSE_BODY;
    private final BodyEditor responseBody;
    private final BodyEditor requestBody;
    private final JRadioButton sideResponse;
    private final JRadioButton sideRequest;
    private final HeaderList headers;
    private final JTextField status = field();
    private final JTextField delay = field();
    private final JRadioButton urlQuery;
    private final JRadioButton urlReplace;
    private final HeaderList query;
    private final ReplaceList urlReplaces;
    private final Cards urlCards = new Cards();
    private final JTextField mockStatus = field();
    private final JTextField mockDelay = field();
    private final HeaderList mockHeaders;
    private final BodyEditor mockBody;
    private final JTextField name = field();
    /** Whether the name was typed: until then it follows the target ({@link NewRewriteRule#defaultName}). */
    private boolean nameEdited;
    /** Set while the name is filled in from the target, so that does not count as typing. */
    private boolean settingName;
    private final JTextArea preview = new JTextArea();
    private final JLabel problem = new JLabel(" ");
    private JButton add;
    private String result;
    /** The form's height when the dialog was last sized; the dialog grows or shrinks with it. */
    private int formHeight = -1;
    private JPanel form;

    /** Shows the wizard; returns the new rule's YAML, or null when it was cancelled. */
    static String show(AppContext ctx, Prefill prefill) {
        return show(ctx, prefill, Action.RESPONSE_BODY);
    }

    /** {@link #show(AppContext, Prefill)} with {@code first} chosen (screenshot mode shows each form). */
    static String show(AppContext ctx, Prefill prefill, Action first) {
        RewriteWizard[] w = {null};
        OeDialog.open(ctx, ctx.m("app.rewrite.wizard.title"), d -> {
            w[0] = new RewriteWizard(ctx, d, prefill == null ? new Prefill(null, null, null) : prefill);
            w[0].action = first;
            w[0].build();
        });
        // Modal: open returns once the dialog is closed.
        return w[0].result;
    }

    private RewriteWizard(AppContext ctx, OeDialog dialog, Prefill p) {
        this.ctx = ctx;
        this.dialog = dialog;
        pathExact = radio("app.rewrite.wizard.path.exact", true);
        pathBelow = radio("app.rewrite.wizard.path.below", false);
        methodAny = radio("app.rewrite.wizard.method.any", true);
        methodOne = radio("app.rewrite.wizard.method.one", false);
        sideResponse = radio("app.rewrite.wizard.side.response", true);
        sideRequest = radio("app.rewrite.wizard.side.request", false);
        urlQuery = radio("app.rewrite.wizard.url.query", true);
        urlReplace = radio("app.rewrite.wizard.body.replace", false);
        // Grouped before any prefill selects one: a group drops the selection of a button added selected.
        group(pathExact, pathBelow);
        group(methodAny, methodOne);
        group(sideResponse, sideRequest);
        group(urlQuery, urlReplace);
        Runnable changed = this::refresh;
        responseBody = new BodyEditor(true, false, changed);
        requestBody = new BodyEditor(true, false, changed);
        mockBody = new BodyEditor(false, true, changed);
        headers = new HeaderList(changed,
                () -> sideRequest.isSelected() ? NewRewriteRule.REQUEST_TEMPLATES : NewRewriteRule.RESPONSE_TEMPLATES,
                () -> sideRequest.isSelected() ? NewRewriteRule.REQUEST_BUNDLES : NewRewriteRule.RESPONSE_BUNDLES).withRow();
        query = new HeaderList(changed, List::of, List::of).withRow();
        urlReplaces = new ReplaceList(changed);
        mockHeaders = new HeaderList(changed, () -> NewRewriteRule.RESPONSE_TEMPLATES, List::of);

        for (String m : METHODS) method.addItem(m);
        method.setEditable(true);
        if (p.host() != null) host.setText(p.host());
        if (p.path() != null) {
            String s = p.path();
            int q = s.indexOf('?');
            path.setText(q >= 0 ? s.substring(0, q) : s);
        }
        if (p.method() != null && !p.method().isBlank()) {
            method.setSelectedItem(p.method().strip());
            methodOne.setSelected(true);
        }
        if (p.responseBody() != null) responseBody.setText(p.responseBody());
        if (p.requestBody() != null) requestBody.setText(p.requestBody());
        mockStatus.setText(p.status() == null ? "200" : String.valueOf(p.status()));
        if (p.contentType() != null) mockHeaders.put(new Header("Content-Type", p.contentType()));
        if (p.status() != null && p.responseBody() != null) mockBody.setText(p.responseBody());
        status.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.status.hint"));
        mockStatus.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.status.hint"));
    }

    private void build() {
        form = new JPanel();
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setOpaque(false);
        form.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, Ui.px(10)));
        stack(form,
                target(),
                line(),
                actionButtons(),
                cardsPanel());

        JScrollPane scroll = Ui.plainScroll(form);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);

        preview.setEditable(false);
        preview.setFont(Ui.mono(11.5f));
        preview.setForeground(Ui.PREVIEW_TEXT);
        preview.setBackground(Ui.META_BG);
        preview.setBorder(Ui.pad(6, 8, 6, 8));
        JScrollPane previewScroll = new JScrollPane(preview);
        previewScroll.setBorder(BorderFactory.createLineBorder(Ui.BORDER));
        previewScroll.setPreferredSize(Ui.dim(0, 110));
        JPanel south = new JPanel(new BorderLayout(0, Ui.px(6)));
        south.setOpaque(false);
        south.setBorder(BorderFactory.createEmptyBorder(Ui.px(12), 0, 0, 0));
        south.add(label(ctx.m("app.rewrite.wizard.preview")), BorderLayout.NORTH);
        south.add(previewScroll, BorderLayout.CENTER);

        // As tall as the form and the preview need, so nothing hides behind a scroll bar; the form
        // scrolls only once that would not fit on the screen.
        JPanel body = new JPanel(new BorderLayout()) {
            @Override
            public Dimension getPreferredSize() {
                int natural = form.getPreferredSize().height + south.getPreferredSize().height;
                return new Dimension(Ui.px(BODY_WIDTH), Math.min(natural, maxBodyHeight()));
            }
        };
        body.setOpaque(false);
        body.add(scroll, BorderLayout.CENTER);
        body.add(south, BorderLayout.SOUTH);
        dialog.body(body);

        problem.setFont(Ui.font(Font.PLAIN, 12f));
        problem.setForeground(Ui.DANGER);
        dialog.footerLeft(problem);
        add = dialog.button(ctx.m("app.rewrite.wizard.add"), true, this::add);
        dialog.button(ctx.m("btn.cancel"), false, dialog::dispose);

        for (JTextComponent t : new JTextComponent[]{host, path, status, delay, mockStatus, mockDelay}) onChange(t, this::refresh);
        onChange(name, () -> {
            if (!settingName) nameEdited = true;
            refresh();
        });
        for (AbstractButton b : new AbstractButton[]{pathExact, pathBelow, methodAny, methodOne, sideResponse, sideRequest}) {
            b.addActionListener(e -> refresh());
        }
        for (AbstractButton b : new AbstractButton[]{urlQuery, urlReplace}) {
            b.addActionListener(e -> {
                showUrlCard();
                refresh();
            });
        }
        method.addActionListener(e -> {
            if (method.getSelectedItem() != null && !methodOne.isSelected()) methodOne.setSelected(true);
            refresh();
        });
        if (method.getEditor().getEditorComponent() instanceof JTextComponent t) onChange(t, this::refresh);
        refresh();
    }

    // ── Sections ────────────────────────────────────────────────

    private JComponent target() {
        JLabel hostHint = hint(ctx.m("app.rewrite.wizard.host.hint"));
        path.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.path.hint"));
        JPanel methodRow = flow(methodAny, methodOne, method);
        return column(
                row(ctx.m("app.rewrite.wizard.host"), under(host, hostHint)),
                row(ctx.m("app.rewrite.wizard.path"), under(path, flow(pathExact, pathBelow))),
                row(ctx.m("app.rewrite.wizard.method"), methodRow),
                // Under the target it is made from: filled in from it, changed only when needed.
                row(ctx.m("app.rewrite.wizard.name"), name));
    }

    private JComponent actionButtons() {
        // No gap of the layout's own: it would also indent the first button.
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        p.setOpaque(false);
        for (Action a : Action.values()) {
            JToggleButton b = new JToggleButton(ctx.m("app.rewrite.wizard.action." + a.name()), a == action);
            b.setFont(Ui.font(Font.BOLD, 12f));
            b.setFocusable(false);
            b.putClientProperty("FlatLaf.style", "arc:6; borderColor:#dee2e6; background:#ffffff; foreground:#495057;"
                    + " hoverBackground:#f5fbec; selectedBackground:#dff2b8; selectedForeground:#3a6b10");
            b.addActionListener(e -> {
                action = a;
                cards.show(a.name());
                refresh();
            });
            actions.add(b);
            if (p.getComponentCount() > 0) p.add(Box.createHorizontalStrut(Ui.px(6)));
            p.add(b);
        }
        return p;
    }

    private JComponent cardsPanel() {
        cards.put(column(note("app.rewrite.wizard.action.RESPONSE_BODY.desc"), responseBody.panel), Action.RESPONSE_BODY.name());
        cards.put(column(note("app.rewrite.wizard.action.MOCK.desc"),
                row(ctx.m("app.rewrite.wizard.status"), narrow(mockStatus)),
                row(ctx.m("app.rewrite.wizard.delay"), flow(narrow(mockDelay), note("app.rewrite.wizard.delay.hint.mock"))),
                row(ctx.m("app.rewrite.wizard.headers"), mockHeaders.panel),
                row(ctx.m("app.rewrite.wizard.body"), mockBody.panel)), Action.MOCK.name());
        cards.put(column(flow(sideResponse, sideRequest), headers.panel), Action.HEADER.name());
        cards.put(column(note("app.rewrite.wizard.action.STATUS.desc"),
                row(ctx.m("app.rewrite.wizard.status"), narrow(status))),
                Action.STATUS.name());
        cards.put(column(note("app.rewrite.wizard.action.DELAY.desc"),
                row(ctx.m("app.rewrite.wizard.delay"), flow(narrow(delay), note("app.rewrite.wizard.delay.hint")))),
                Action.DELAY.name());
        urlCards.put(column(note("app.rewrite.wizard.url.query.hint"), query.panel), "query");
        urlCards.put(column(note("app.rewrite.wizard.url.replace.hint"), urlReplaces.panel), "replace");
        showUrlCard();
        cards.put(column(flow(urlQuery, urlReplace), urlCards), Action.URL.name());
        cards.put(column(note("app.rewrite.wizard.action.REQUEST_BODY.desc"), requestBody.panel), Action.REQUEST_BODY.name());
        cards.show(action.name());
        return cards;
    }

    private void showUrlCard() {
        urlCards.show(urlReplace.isSelected() ? "replace" : "query");
    }

    // ── State ───────────────────────────────────────────────────

    private NewRewriteRule rule() {
        String m = methodOne.isSelected() && method.getEditor().getItem() != null ? String.valueOf(method.getEditor().getItem()) : "";
        return switch (action) {
            case RESPONSE_BODY -> rule(m, null, List.of(), null, null, responseBody.body());
            case REQUEST_BODY -> rule(m, null, List.of(), null, null, requestBody.body());
            case HEADER -> rule(m, sideRequest.isSelected() ? Side.REQUEST : Side.RESPONSE, headers.headers(), null, null, null);
            case STATUS -> rule(m, null, List.of(), status.getText(), null, null);
            case DELAY -> rule(m, null, List.of(), null, delay.getText(), null);
            case URL -> urlReplace.isSelected()
                    ? rule(m, null, List.of(), null, null, urlReplaces.body())
                    : rule(m, null, query.headers(), null, null, null);
            case MOCK -> rule(m, null, mockHeaders.headers(), mockStatus.getText(), mockDelay.getText(), mockBody.body());
        };
    }

    private NewRewriteRule rule(String m, Side side, List<Header> hs, String st, String dl, Body body) {
        return new NewRewriteRule(name.getText(), host.getText(), path.getText(), pathBelow.isSelected(), m,
                action, side, hs, st, dl, body);
    }

    private void refresh() {
        if (add == null) return; // still being built
        NewRewriteRule r = rule();
        if (!nameEdited && !settingName && !name.getText().equals(r.defaultName())) {
            // Later, not now: this may run inside another field's change notification, and the
            // name's own notification would run refresh again with the name half replaced.
            SwingUtilities.invokeLater(this::followTarget);
        }
        String yaml = r.yaml();
        preview.setText(yaml);
        preview.setCaretPosition(0);
        String why = firstProblem(r, yaml);
        problem.setText(why == null ? " " : why);
        add.setEnabled(why == null);
        fitToForm();
    }

    /** The most the body may take: the screen's height without the dialog's header and footer. */
    private int maxBodyHeight() {
        GraphicsConfiguration gc = ctx.frame().getGraphicsConfiguration();
        Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return gc.getBounds().height - in.top - in.bottom - Ui.px(CHROME);
    }

    /**
     * Resizes the dialog when the form's height changed (a row added or removed, another action or
     * body mode): it keeps its top edge and grows downwards, moving up only as far as the screen needs.
     */
    private void fitToForm() {
        int h = form.getPreferredSize().height;
        if (h == formHeight) {
            // Measuring an invalid form leaves its sizes cached in the BoxLayouts, and a row added before
            // the next layout would not clear them (Swing stops at an ancestor that is already invalid):
            // the row stayed hidden. Laid out now, the next change reaches every ancestor again.
            form.validate();
            return;
        }
        formHeight = h;
        if (!dialog.isShowing()) return; // sized by showCentered the first time
        int width = dialog.getWidth();
        dialog.pack();
        dialog.setSize(width, dialog.getHeight());
        GraphicsConfiguration gc = dialog.getGraphicsConfiguration();
        Rectangle screen = gc.getBounds();
        Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        int bottom = screen.y + screen.height - in.bottom;
        int y = Math.max(screen.y + in.top, Math.min(dialog.getY(), bottom - dialog.getHeight()));
        if (y != dialog.getY()) dialog.setLocation(dialog.getX(), y);
    }

    /** Fills in the name from the target while it has not been typed. */
    private void followTarget() {
        if (nameEdited) return;
        String n = rule().defaultName();
        if (n.equals(name.getText())) return;
        settingName = true;
        try {
            name.setText(n);
            name.setCaretPosition(0);
        } finally {
            settingName = false;
        }
        refresh();
    }

    /**
     * Why the rule cannot be added yet, in the order of the form: the target (host, path, method),
     * the name (required; oe-proxy would label a rule without one by its position), then the action.
     * Null when none.
     */
    private String firstProblem(NewRewriteRule r, String yaml) {
        List<RewriteProblem> problems = RewriteRules.problems(yaml);
        RewriteProblem first = problems.isEmpty() ? null : problems.get(0);
        if (first != null && TARGET_PROBLEMS.contains(first.code())) return message(first);
        if (r.name() == null || r.name().isBlank()) return ctx.m("app.rewrite.wizard.error.name.required");
        return first == null ? null : message(first);
    }

    /** A problem of the rule's text in the form's words; oe-proxy's own message for one the form cannot cause. */
    private String message(RewriteProblem p) {
        String detail = p.detail() == null ? "" : p.detail();
        String key = "app.rewrite.wizard.error." + p.code();
        String s = ctx.m(key, detail);
        return !s.equals(key) ? s : ctx.m("app.rewrite.problem." + p.code(), detail);
    }

    private void add() {
        NewRewriteRule r = rule();
        if (firstProblem(r, r.yaml()) != null) return;
        result = r.yaml();
        dialog.dispose();
    }

    // ── Building blocks ─────────────────────────────────────────

    private static JTextField field() {
        return Ui.formField(new JTextField(), "");
    }

    private JRadioButton radio(String key, boolean selected) {
        JRadioButton r = new JRadioButton(ctx.m(key), selected);
        r.setOpaque(false);
        r.setFocusable(false);
        r.setFont(Ui.font(Font.PLAIN, 12.5f));
        return r;
    }

    private static void group(AbstractButton... bs) {
        ButtonGroup g = new ButtonGroup();
        for (AbstractButton b : bs) g.add(b);
    }

    private static JLabel hint(String text) {
        JLabel l = new JLabel(text);
        l.setFont(Ui.font(Font.PLAIN, 11.5f));
        l.setForeground(Ui.MUTED);
        return l;
    }

    private JComponent note(String key) {
        return hint(ctx.m(key));
    }

    private static JComponent narrow(JTextField f) {
        f.setColumns(6);
        JPanel p = new JPanel(new BorderLayout());
        p.setOpaque(false);
        p.add(f, BorderLayout.WEST);
        return p;
    }

    private static JPanel flow(JComponent... cs) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        p.setOpaque(false);
        for (int i = 0; i < cs.length; i++) {
            if (i > 0) p.add(Box.createHorizontalStrut(Ui.px(12)));
            p.add(cs[i]);
        }
        return p;
    }

    /** A field with lines under it, all as wide as the field's column. */
    private static JComponent under(JComponent field, JComponent... below) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        field.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.add(field);
        for (JComponent b : below) {
            b.setAlignmentX(Component.LEFT_ALIGNMENT);
            p.add(Box.createVerticalStrut(Ui.px(4)));
            p.add(b);
        }
        return p;
    }

    /** A label in a fixed-width column and the field next to it. */
    private static JComponent row(String label, JComponent field) {
        JLabel l = label(label);
        l.setPreferredSize(new Dimension(Ui.px(LABEL_WIDTH), l.getPreferredSize().height));
        l.setVerticalAlignment(SwingConstants.TOP);
        l.setBorder(BorderFactory.createEmptyBorder(Ui.px(6), 0, 0, 0));
        JPanel p = new JPanel(new BorderLayout(Ui.px(8), 0));
        p.setOpaque(false);
        p.add(l, BorderLayout.WEST);
        p.add(field, BorderLayout.CENTER);
        return p;
    }

    private static void onChange(JTextComponent t, Runnable r) {
        t.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                r.run();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                r.run();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
            }
        });
    }

    private JButton addRowButton(Runnable action) {
        JButton b = Ui.secondary(ctx.m("app.rewrite.wizard.row.add"), "square-plus", action);
        return b;
    }

    private JButton removeRowButton(Runnable action) {
        return Ui.iconButton("x", ctx.m("app.rewrite.wizard.row.remove"), true, action);
    }

    // ── Body ────────────────────────────────────────────────────

    /** A body: text or a file replacing it whole, or find-and-replace edits (or none, for a mock). */
    private final class BodyEditor {

        final JPanel panel;
        private final JRadioButton none;
        private final JRadioButton text;
        private final JRadioButton file;
        private final JRadioButton replace;
        private final JTextArea textArea = new JTextArea(6, 20);
        private final JTextField fileField = field();
        private final ReplaceList replaces;
        private final Cards modeCards = new Cards();
        private final Runnable changed;

        BodyEditor(boolean withReplace, boolean withNone, Runnable changed) {
            this.changed = changed;
            none = withNone ? radio("app.rewrite.wizard.body.none", true) : null;
            text = radio("app.rewrite.wizard.body.text", !withNone);
            file = radio("app.rewrite.wizard.body.file", false);
            replace = withReplace ? radio("app.rewrite.wizard.body.replace", false) : null;
            List<JComponent> modes = new ArrayList<>();
            ButtonGroup g = new ButtonGroup();
            for (JRadioButton r : new JRadioButton[]{none, text, file, replace}) {
                if (r == null) continue;
                g.add(r);
                modes.add(r);
                r.addActionListener(e -> show());
            }

            textArea.setFont(Ui.mono(12f));
            textArea.setLineWrap(false);
            onChange(textArea, changed);
            JScrollPane textScroll = new JScrollPane(textArea);
            textScroll.setBorder(BorderFactory.createLineBorder(Ui.BORDER));
            textScroll.setPreferredSize(Ui.dim(0, 120));

            onChange(fileField, changed);
            JButton browse = Ui.secondary(ctx.m("app.rewrite.wizard.file.browse"), "folder-open", this::browse);
            JPanel fileRow = new JPanel(new BorderLayout(Ui.px(6), 0));
            fileRow.setOpaque(false);
            fileRow.add(fileField, BorderLayout.CENTER);
            fileRow.add(browse, BorderLayout.EAST);

            replaces = new ReplaceList(changed);

            JPanel empty = new JPanel();
            empty.setOpaque(false);
            empty.setPreferredSize(new Dimension(0, 0));
            modeCards.put(empty, "none");
            modeCards.put(textScroll, "text");
            modeCards.put(fileRow, "file");
            modeCards.put(replaces.panel, "replace");

            panel = new JPanel(new BorderLayout(0, Ui.px(6)));
            panel.setOpaque(false);
            panel.add(flow(modes.toArray(new JComponent[0])), BorderLayout.NORTH);
            panel.add(modeCards, BorderLayout.CENTER);
            show();
        }

        void setText(String s) {
            textArea.setText(s);
            textArea.setCaretPosition(0);
            text.setSelected(true);
            show();
        }

        Body body() {
            if (none != null && none.isSelected()) return null;
            if (file.isSelected()) return Body.file(fileField.getText());
            if (replace != null && replace.isSelected()) return replaces.body();
            return Body.text(textArea.getText());
        }

        private void show() {
            String card = none != null && none.isSelected() ? "none" : file.isSelected() ? "file"
                    : replace != null && replace.isSelected() ? "replace" : "text";
            modeCards.show(card);
            changed.run();
        }

        private void browse() {
            JFileChooser fc = new JFileChooser();
            String now = fileField.getText().strip();
            if (!now.isEmpty()) fc.setSelectedFile(new File(now));
            if (fc.showOpenDialog(dialog) != JFileChooser.APPROVE_OPTION) return;
            fileField.setText(fc.getSelectedFile().getAbsolutePath());
        }
    }

    /** Find-and-replace edits, one a row; always at least one. */
    private final class ReplaceList {

        final JPanel panel = new JPanel(new BorderLayout(0, Ui.px(6)));
        private final JPanel rows = new JPanel();
        private final List<JComponent[]> items = new ArrayList<>();
        private final Runnable changed;

        ReplaceList(Runnable changed) {
            this.changed = changed;
            rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
            rows.setOpaque(false);
            panel.setOpaque(false);
            panel.add(rows, BorderLayout.CENTER);
            panel.add(flow(addRowButton(() -> add("", "", false))), BorderLayout.SOUTH);
            add("", "", false);
        }

        Body body() {
            List<Replace> out = new ArrayList<>();
            for (JComponent[] r : items) {
                out.add(new Replace(((JTextField) r[0]).getText(), ((JTextField) r[1]).getText(), ((JCheckBox) r[2]).isSelected()));
            }
            return Body.replace(out);
        }

        private void add(String find, String with, boolean regex) {
            JTextField f = field();
            JTextField w = field();
            f.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.find"));
            w.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.with"));
            f.setText(find);
            w.setText(with);
            JCheckBox re = new JCheckBox(ctx.m("app.rewrite.wizard.regex"), regex);
            re.setOpaque(false);
            re.setFocusable(false);
            re.setFont(Ui.font(Font.PLAIN, 12f));
            JComponent[] parts = {f, w, re};
            JPanel row = new JPanel(new GridLayout(1, 2, Ui.px(6), 0));
            row.setOpaque(false);
            row.add(f);
            row.add(w);
            JPanel line = new JPanel(new BorderLayout(Ui.px(6), 0));
            line.setOpaque(false);
            line.add(row, BorderLayout.CENTER);
            JPanel east = flow(re);
            JButton remove = removeRowButton(() -> {
                if (items.size() <= 1) return;
                items.remove(parts);
                rows.remove(line);
                rows.revalidate();
                changed.run();
            });
            east.add(remove);
            line.add(east, BorderLayout.EAST);
            line.setAlignmentX(Component.LEFT_ALIGNMENT);
            line.setBorder(BorderFactory.createEmptyBorder(0, 0, Ui.px(4), 0));
            onChange(f, changed);
            onChange(w, changed);
            re.addActionListener(e -> changed.run());
            items.add(parts);
            rows.add(line);
            rows.revalidate();
            changed.run();
        }
    }

    /**
     * Shows one of its parts at a time, as tall as that part: unlike a {@code CardLayout}, which is as
     * tall as its tallest part, so a short form would leave a gap.
     */
    private static final class Cards extends JPanel {
        private final java.util.Map<String, JComponent> parts = new java.util.HashMap<>();

        Cards() {
            super(new BorderLayout());
            setOpaque(false);
        }

        void put(JComponent c, String name) {
            parts.put(name, c);
        }

        void show(String name) {
            removeAll();
            add(parts.get(name), BorderLayout.CENTER);
            revalidate();
            repaint();
        }
    }

    // ── Headers ─────────────────────────────────────────────────

    /**
     * Header changes: each row sets a header to a value or removes it. Its templates button fills in
     * an often used one ({@link NewRewriteRule#RESPONSE_TEMPLATES}, {@link NewRewriteRule#REQUEST_TEMPLATES}),
     * or several at once ({@link NewRewriteRule.Bundle}); without templates there is no such button.
     * The query parameters of a URL use it too.
     */
    private final class HeaderList {

        final JPanel panel;
        private final JPanel rows = new JPanel();
        private final List<Object[]> items = new ArrayList<>();
        private final Runnable changed;
        private final java.util.function.Supplier<List<Header>> templates;
        private final java.util.function.Supplier<List<NewRewriteRule.Bundle>> bundles;

        HeaderList(Runnable changed, java.util.function.Supplier<List<Header>> templates,
                   java.util.function.Supplier<List<NewRewriteRule.Bundle>> bundles) {
            this.changed = changed;
            this.templates = templates;
            this.bundles = bundles;
            rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
            rows.setOpaque(false);
            panel = new JPanel(new BorderLayout(0, Ui.px(6)));
            panel.setOpaque(false);
            panel.add(rows, BorderLayout.CENTER);
            if (templates.get().isEmpty()) {
                panel.add(flow(addRowButton(this::addRow)), BorderLayout.SOUTH);
                return;
            }
            JButton[] menuButton = {null};
            menuButton[0] = Ui.secondary(ctx.m("app.rewrite.wizard.templates"), "chevron-down", () -> showTemplates(menuButton[0]));
            panel.add(flow(addRowButton(this::addRow), menuButton[0]), BorderLayout.SOUTH);
        }

        private void showTemplates(JButton from) {
            JPopupMenu menu = new JPopupMenu();
            for (NewRewriteRule.Bundle b : bundles.get()) {
                menu.add(templateItem(ctx.m(b.key()), () -> b.headers().forEach(this::useTemplate)));
            }
            if (menu.getComponentCount() > 0) menu.addSeparator();
            for (Header h : templates.get()) {
                String text = h.value() == null ? ctx.m("app.rewrite.wizard.template.remove", h.name()) : h.line();
                menu.add(templateItem(text, () -> useTemplate(h)));
            }
            menu.show(from, 0, from.getHeight());
        }

        private JMenuItem templateItem(String text, Runnable use) {
            JMenuItem item = new JMenuItem(text);
            item.putClientProperty("html.disable", Boolean.TRUE);
            item.putClientProperty("FlatLaf.style", "selectionInsets:0,6,0,6; selectionArc:6;"
                    + " selectionBackground:#dff2b8; selectionForeground:#3a6b10");
            item.addActionListener(e -> use.run());
            return item;
        }

        /** Adds a row with {@code h}, without moving the focus. */
        void put(Header h) {
            fill(addRow(), h);
        }

        /** Fills the last row when it is still empty, else a new one, with {@code h}. */
        private void useTemplate(Header h) {
            Object[] last = items.isEmpty() ? null : items.get(items.size() - 1);
            boolean empty = last != null && ((JTextField) last[1]).getText().isBlank() && ((JTextField) last[2]).getText().isBlank();
            Object[] item = empty ? last : addRow();
            JTextField value = fill(item, h);
            // A value to finish (a token after "Bearer "): the caret waits at its end.
            if (h.value() != null) {
                value.requestFocusInWindow();
                value.setCaretPosition(value.getText().length());
            }
        }

        private JTextField fill(Object[] item, Header h) {
            @SuppressWarnings("unchecked")
            JComboBox<String> kind = (JComboBox<String>) item[0];
            kind.setSelectedIndex(h.value() == null ? 1 : 0);
            ((JTextField) item[1]).setText(h.name());
            JTextField value = (JTextField) item[2];
            value.setText(h.value() == null ? "" : h.value());
            return value;
        }

        /** Starts with one empty row, for a list that needs at least one. */
        HeaderList withRow() {
            addRow();
            return this;
        }

        List<Header> headers() {
            List<Header> out = new ArrayList<>();
            for (Object[] it : items) {
                @SuppressWarnings("unchecked")
                JComboBox<String> kind = (JComboBox<String>) it[0];
                String n = ((JTextField) it[1]).getText();
                String v = ((JTextField) it[2]).getText();
                out.add(new Header(n, kind.getSelectedIndex() == 1 ? null : v));
            }
            return out;
        }

        private Object[] addRow() {
            JComboBox<String> kind = Ui.combo();
            kind.addItem(ctx.m("app.rewrite.wizard.header.set"));
            kind.addItem(ctx.m("app.rewrite.wizard.header.remove"));
            JTextField n = field();
            JTextField v = field();
            n.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.header.name"));
            v.putClientProperty("JTextField.placeholderText", ctx.m("app.rewrite.wizard.header.value"));
            Object[] item = {kind, n, v};
            JPanel fields = new JPanel(new GridLayout(1, 2, Ui.px(6), 0));
            fields.setOpaque(false);
            fields.add(n);
            fields.add(v);
            JPanel line = new JPanel(new BorderLayout(Ui.px(6), 0));
            line.setOpaque(false);
            line.add(kind, BorderLayout.WEST);
            line.add(fields, BorderLayout.CENTER);
            line.add(removeRowButton(() -> {
                items.remove(item);
                rows.remove(line);
                rows.revalidate();
                rows.repaint();
                changed.run();
            }), BorderLayout.EAST);
            line.setAlignmentX(Component.LEFT_ALIGNMENT);
            line.setBorder(BorderFactory.createEmptyBorder(0, 0, Ui.px(4), 0));
            kind.addActionListener(e -> {
                v.setEnabled(kind.getSelectedIndex() == 0);
                changed.run();
            });
            onChange(n, changed);
            onChange(v, changed);
            items.add(item);
            rows.add(line);
            rows.revalidate();
            changed.run();
            return item;
        }
    }
}
