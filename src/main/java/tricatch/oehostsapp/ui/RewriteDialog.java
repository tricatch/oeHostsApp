package tricatch.oehostsapp.ui;

import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;
import tricatch.oehostsapp.proxy.Rewrite;

import javax.swing.*;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.function.Consumer;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/**
 * Network → Rewrite rules, a dialog: the stored rules as a list, each with a switch (which writes
 * the rule's {@code enabled}) and a delete button and, for a rule whose domain does not pass
 * oe-proxy, a button that adds it to the SSL proxy; new rules come from {@link RewriteWizard}. There
 * is no text editor (the owner's decision): every change is stored and put in force at once
 * ({@link #save}), as Rewrite closes no connection. The on/off switch of Rewrite itself is not here
 * but in the navbar ({@link RewriteControls}).
 */
final class RewriteDialog {

    private static final int WIDTH = 620;
    private static final int HEIGHT = 460;
    /** What the dialog's header and footer and the OS's bars need besides the body. */
    private static final int CHROME = 150;
    /** What the empty-list note leaves free on its two sides inside the list's box. */
    private static final int NOTE_MARGIN = 40;
    private static final Color UNREACHED = new Color(0xb8860b);

    private final AppContext ctx;
    private final OeDialog dialog;
    private final Consumer<String> addSslDomain;
    private final JLabel status = SettingsKit.status();
    private final JPanel list = new JPanel(new GridBagLayout());
    private final JPanel listCards = new JPanel(new CardLayout());
    private final JTextPane listNote = desc("");

    /** @param addSslDomain adds a domain to the SSL proxy (and turns it on) */
    static void show(AppContext ctx, Consumer<String> addSslDomain) {
        OeDialog.open(ctx, ctx.m("app.rewrite.dialog.title"), d -> new RewriteDialog(ctx, d, addSslDomain).build());
    }

    /**
     * Stores {@code next} as the rules and puts them in force; returns why not when it has problems
     * (the stored rules stay as they were), else null.
     */
    static String save(AppContext ctx, String next) {
        if (!RewriteRules.problems(next).isEmpty()) return ctx.m("app.rewrite.save.invalid");
        if (!ctx.saveSettings(s -> s.rewrite.rules = next)) return ctx.m("status.save.failed");
        ctx.fireSettingsChanged(); // puts the rules in force (RewriteControls)
        return null;
    }

    /** "Rule added", saying when Rewrite is off that it applies once turned on. */
    static String addedMessage(AppContext ctx) {
        return ctx.m(ctx.settings(st -> st.rewrite.enabled) ? "app.rewrite.added" : "app.rewrite.added.off");
    }

    private RewriteDialog(AppContext ctx, OeDialog dialog, Consumer<String> addSslDomain) {
        this.ctx = ctx;
        this.dialog = dialog;
        this.addSslDomain = addSslDomain;
    }

    private int bodyWidth() {
        return Math.min(WIDTH, (screen().width * 100 / Ui.px(100)) - 60);
    }

    private int bodyHeight() {
        return Math.min(HEIGHT, (screen().height * 100 / Ui.px(100)) - CHROME);
    }

    private Rectangle screen() {
        GraphicsConfiguration gc = ctx.frame().getGraphicsConfiguration();
        Rectangle r = new Rectangle(gc.getBounds());
        Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        r.width -= in.left + in.right;
        r.height -= in.top + in.bottom;
        return r;
    }

    private void build() {
        int width = bodyWidth();
        JTextPane about = desc(ctx.m("app.rewrite.desc"));
        Dialogs.fixWidth(about, width);
        JComponent top = column(about, heading(ctx.m("app.rewrite.list.title")));

        list.setBackground(Color.WHITE);
        list.setBorder(BorderFactory.createEmptyBorder(Ui.px(2), Ui.px(4), Ui.px(2), 0));
        JScrollPane scroll = Ui.plainScroll(list);
        scroll.getViewport().setBackground(Color.WHITE);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        // No rules (or stored rules that do not parse): the note sits in the same framed box as the
        // list, centered, so it reads as the list's state rather than another line of the description.
        JPanel note = new JPanel(new GridBagLayout());
        note.setBackground(Color.WHITE);
        note.add(listNote);
        listCards.setBackground(Color.WHITE);
        listCards.add(scroll, "list");
        listCards.add(note, "note");

        JPanel body = new JPanel(new BorderLayout(0, Ui.px(10)));
        body.setOpaque(false);
        body.add(top, BorderLayout.NORTH);
        body.add(framed(listCards), BorderLayout.CENTER);
        body.add(rightAligned(Ui.secondary(ctx.m("app.rewrite.wizard.open"), "square-plus", this::addWithWizard)), BorderLayout.SOUTH);
        body.setPreferredSize(Ui.dim(width, bodyHeight()));
        dialog.body(body);
        dialog.footerLeft(status);
        dialog.button(ctx.m("btn.close"), false, dialog::dispose);

        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowActivated(WindowEvent e) {
                // The SSL proxy's domains, the selected vhosts or the rules (MCP) may have changed meanwhile.
                fill();
            }
        });
        fill();
    }

    private String stored() {
        return ctx.settings(st -> st.rewrite.rules);
    }

    /** Stores {@code next}, shows why not on failure, and redraws the list. */
    private boolean store(String next) {
        String why = save(ctx, next);
        if (why != null) error(status, why);
        fill();
        return why == null;
    }

    private void addWithWizard() {
        String rule = RewriteWizard.show(ctx, null);
        if (rule == null) return;
        if (store(Rewrite.withRule(stored(), rule))) ok(status, addedMessage(ctx));
    }

    private void setEnabled(int index, boolean on) {
        String text = stored();
        String next = Rewrite.withEnabled(text, index, on);
        if (next == null || next.equals(text)) return;
        store(next);
    }

    private void delete(int index, String label) {
        if (!OeDialog.confirm(ctx, ctx.m("app.rewrite.delete.title"), ctx.m("app.rewrite.delete.confirm", label))) return;
        String next = Rewrite.withoutRule(stored(), index);
        if (next == null) {
            error(status, ctx.m("app.rewrite.delete.failed"));
            return;
        }
        if (store(next)) ok(status, ctx.m("app.rewrite.deleted"));
    }

    // ── Rule list ───────────────────────────────────────────────

    private void fill() {
        String text = stored();
        boolean valid = RewriteRules.problems(text).isEmpty();
        list.removeAll();
        RewriteRules rules = valid ? Rewrite.parseOrNone(text) : RewriteRules.NONE;
        if (!valid || rules.rules().isEmpty()) {
            listNote.setText(ctx.m(valid ? "app.rewrite.list.none" : "app.rewrite.list.invalid"));
            javax.swing.text.SimpleAttributeSet center = new javax.swing.text.SimpleAttributeSet();
            javax.swing.text.StyleConstants.setAlignment(center, javax.swing.text.StyleConstants.ALIGN_CENTER);
            listNote.getStyledDocument().setParagraphAttributes(0, listNote.getDocument().getLength(), center, false);
            listNote.setPreferredSize(null);
            // Narrower than the box, so a wrapped note keeps a margin from the frame.
            Dialogs.fixWidth(listNote, bodyWidth() - NOTE_MARGIN);
            ((CardLayout) listCards.getLayout()).show(listCards, "note");
            return;
        }
        GridBagConstraints c = new GridBagConstraints();
        List<RewriteRule> all = rules.rules();
        for (int i = 0; i < all.size(); i++) {
            RewriteRule r = all.get(i);
            int index = i;
            boolean reached = Rewrite.reaches(ctx.rawStore(), r.host());

            Switch sw = new Switch(r.enabled(), Ui.BC500, 0.85f);
            if (Rewrite.withEnabled(text, index, !r.enabled()) == null) {
                sw.setEnabled(false);
                sw.setToolTipText(ctx.m("app.rewrite.list.flow"));
            } else {
                sw.onChange(on -> setEnabled(index, on));
            }
            c.gridy = i * 2;
            c.gridx = 0;
            c.gridwidth = 1;
            c.anchor = GridBagConstraints.WEST;
            c.weightx = 0;
            c.fill = GridBagConstraints.NONE;
            c.insets = new Insets(Ui.px(6), Ui.px(4), 0, Ui.px(10));
            list.add(sw, c);

            JLabel name = new JLabel(r.label());
            name.putClientProperty("html.disable", Boolean.TRUE);
            name.setFont(Ui.font(Font.BOLD, 12.5f));
            if (r.mock()) {
                // After the name, so the names stay lined up; a name cut off keeps its badge.
                name.setIcon(Ui.badge(ctx.m("app.rewrite.badge.mock")));
                name.setHorizontalTextPosition(SwingConstants.LEADING);
                name.setIconTextGap(Ui.px(8));
            }
            name.setForeground(r.enabled() ? Ui.TEXT : Ui.MUTED);
            name.setMinimumSize(new Dimension(0, name.getPreferredSize().height));
            c.gridx = 1;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.insets = new Insets(Ui.px(6), 0, 0, Ui.px(8));
            list.add(name, c);

            Component sslAction = Box.createRigidArea(new Dimension(1, 1));
            if (r.enabled() && !reached && !r.host().startsWith("*.")) {
                sslAction = Ui.iconButton("lock-open", ctx.m("app.rewrite.list.add.ssl"), false, () -> {
                    addSslDomain.accept(r.host());
                    // The SSL proxy is applied in the background; the list catches up then.
                    Timer t = new Timer(600, e -> fill());
                    t.setRepeats(false);
                    t.start();
                });
            }
            c.gridx = 2;
            c.weightx = 0;
            c.fill = GridBagConstraints.NONE;
            c.anchor = GridBagConstraints.EAST;
            c.insets = new Insets(Ui.px(6), 0, 0, 0);
            list.add(sslAction, c);

            JButton delete = Ui.iconButton("trash", ctx.m("app.rewrite.delete.title"), true, () -> delete(index, r.label()));
            c.gridx = 3;
            c.insets = new Insets(Ui.px(6), 0, 0, Ui.px(4));
            list.add(delete, c);

            String where = r.host() + (r.paths().equals(List.of("/**")) ? "" : " " + String.join(", ", r.paths()))
                    + (r.methods().isEmpty() ? "" : "  " + String.join(", ", r.methods()));
            JLabel detail = new JLabel(r.enabled() && !reached ? where + "  —  " + ctx.m("app.rewrite.list.unreached") : where);
            detail.putClientProperty("html.disable", Boolean.TRUE);
            detail.setFont(Ui.mono(11.5f));
            detail.setForeground(r.enabled() && !reached ? UNREACHED : Ui.MUTED);
            detail.setToolTipText(Ui.plain(detail.getText()));
            detail.setMinimumSize(new Dimension(0, detail.getPreferredSize().height));
            c.gridy = i * 2 + 1;
            c.gridx = 1;
            c.gridwidth = 3;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.anchor = GridBagConstraints.WEST;
            c.insets = new Insets(Ui.px(2), 0, Ui.px(6), Ui.px(4));
            list.add(detail, c);
        }
        // Takes the rest of the height, so a few rows start at the top.
        c.gridy = all.size() * 2;
        c.gridx = 0;
        c.gridwidth = 4;
        c.weightx = 0;
        c.weighty = 1;
        c.fill = GridBagConstraints.NONE;
        list.add(Box.createGlue(), c);
        ((CardLayout) listCards.getLayout()).show(listCards, "list");
        list.revalidate();
        list.repaint();
    }
}
