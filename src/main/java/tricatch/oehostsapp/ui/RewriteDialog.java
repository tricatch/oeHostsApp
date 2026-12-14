package tricatch.oehostsapp.ui;

import org.fife.ui.rsyntaxtextarea.SyntaxConstants;
import tricatch.oe.proxy.rewrite.RewriteProblem;
import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;
import tricatch.oehostsapp.proxy.Rewrite;

import javax.swing.*;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.function.Consumer;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/**
 * Network → Rewrite rules, a dialog: the rules' YAML on the left (oe-proxy's syntax, checked by
 * oe-proxy's {@link RewriteRules#problems}), put in force by Apply rather than autosave; on the
 * right the rules with a switch each (which writes the rule's {@code enabled}) and, for a rule
 * whose domain does not pass oe-proxy, why and a button that adds it to the SSL proxy. The on/off
 * switch of Rewrite itself is not here but in the navbar ({@link RewriteControls}).
 */
final class RewriteDialog {

    private static final int WIDTH = 980;
    private static final int HEIGHT = 560;
    /** What the dialog's header and footer and the OS's bars need besides the body. */
    private static final int CHROME = 150;
    private static final int HALVES_GAP = 24, RIGHT_INSET = 21;
    /** Typing is checked this long after the last key, not on every key. */
    private static final int CHECK_MS = 250;
    private static final Color PROBLEM_LINE = new Color(255, 0, 0, 28);
    /** What the empty-list note leaves free on its two sides inside the list's box. */
    private static final int NOTE_MARGIN = 40;

    /** Edits not applied yet, kept when the dialog closes for as long as the stored rules are the same. */
    private record Draft(String base, String text) {}

    private static Draft draft;

    private final AppContext ctx;
    private final OeDialog dialog;
    private final Consumer<String> addSslDomain;
    private final int halfWidth;
    private final CodeEditor editor = new CodeEditor(SyntaxConstants.SYNTAX_STYLE_YAML);
    private final JLabel status = SettingsKit.status();
    private final JTextPane problem = desc("");
    private final JPanel list = new JPanel(new GridBagLayout());
    private final JPanel listCards = new JPanel(new CardLayout());
    private final JTextPane listNote = desc("");
    private final Timer checkTimer;
    private JButton apply;

    private String saved;

    /**
     * @param rule         a new rule's text to append to the rules, or null
     * @param addSslDomain adds a domain to the SSL proxy (and turns it on)
     */
    static void show(AppContext ctx, String rule, Consumer<String> addSslDomain) {
        OeDialog.open(ctx, ctx.m("app.rewrite.dialog.title"), d -> new RewriteDialog(ctx, d, rule, addSslDomain).build());
    }

    private RewriteDialog(AppContext ctx, OeDialog dialog, String rule, Consumer<String> addSslDomain) {
        this.ctx = ctx;
        this.dialog = dialog;
        this.addSslDomain = addSslDomain;
        halfWidth = (bodyWidth() - HALVES_GAP) / 2;
        saved = ctx.settings(st -> st.rewrite.rules);
        String text = draft != null && draft.base().equals(saved) ? draft.text() : saved;
        if (rule != null) text = Rewrite.withRule(text, rule);
        editor.setText(text);
        if (rule != null) {
            int at = text.length() - rule.length();
            editor.goTo(editor.area.getDocument().getDefaultRootElement().getElementIndex(at), 0);
            draft = new Draft(saved, text);
        }
        problem.setForeground(Ui.DANGER);
        checkTimer = new Timer(CHECK_MS, e -> check());
        checkTimer.setRepeats(false);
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
        JPanel body = (JPanel) halves(left(), right());
        body.setPreferredSize(Ui.dim(bodyWidth(), bodyHeight()));
        dialog.body(body);
        dialog.footerLeft(status);
        apply = dialog.button(ctx.m("app.rewrite.apply"), true, this::apply);
        dialog.button(ctx.m("btn.close"), false, dialog::dispose);

        dialog.getRootPane().registerKeyboardAction(e -> apply(),
                KeyStroke.getKeyStroke(KeyEvent.VK_S, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                editor.area.requestFocusInWindow();
            }

            @Override
            public void windowActivated(WindowEvent e) {
                // The SSL proxy's domains or the selected vhosts may have changed meanwhile.
                check();
            }

            @Override
            public void windowClosed(WindowEvent e) {
                checkTimer.stop();
            }
        });
        editor.onEdit(this::edited);
        check();
        showDirty();
    }

    private JComponent left() {
        JTextPane about = desc(ctx.m("app.rewrite.desc"));
        Dialogs.fixWidth(about, halfWidth);
        JComponent syntax = keyedDesc(ctx.m("app.rewrite.syntax"), halfWidth);
        JPanel p = new JPanel(new BorderLayout(0, Ui.px(8)));
        p.setOpaque(false);
        p.add(OeDialog.stack(14, about, label(ctx.m("app.rewrite.rules"))), BorderLayout.NORTH);
        p.add(framed(editor.scroll), BorderLayout.CENTER);
        p.add(column(problem, syntax), BorderLayout.SOUTH);
        return p;
    }

    private JComponent right() {
        int width = halfWidth - RIGHT_INSET;
        JTextPane listDesc = desc(ctx.m("app.rewrite.list.desc"));
        Dialogs.fixWidth(listDesc, width);
        JComponent top = column(heading(ctx.m("app.rewrite.list.title")), listDesc);

        list.setBackground(Color.WHITE);
        JScrollPane scroll = Ui.plainScroll(list);
        scroll.getViewport().setBackground(Color.WHITE);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        // No rules (or rules that do not parse): the note sits in the same framed box as the list,
        // centered, so it reads as the list's state rather than another line of the description.
        JPanel note = new JPanel(new GridBagLayout());
        note.setBackground(Color.WHITE);
        note.add(listNote);
        listCards.setBackground(Color.WHITE);
        listCards.add(scroll, "list");
        listCards.add(note, "note");

        JPanel p = new JPanel(new BorderLayout(0, Ui.px(10)));
        p.setOpaque(false);
        p.add(top, BorderLayout.NORTH);
        p.add(framed(listCards), BorderLayout.CENTER);
        return p;
    }

    // ── Edit, check and apply ───────────────────────────────────

    private void edited() {
        String now = editor.getText();
        draft = now.equals(saved) ? null : new Draft(saved, now);
        showDirty();
        checkTimer.restart();
    }

    private void showDirty() {
        if (status.getClientProperty("flash") instanceof Timer t) t.stop();
        status.setForeground(Ui.MUTED);
        status.setText(editor.getText().equals(saved) ? " " : ctx.m("app.rewrite.unapplied"));
    }

    /** Marks the first problem and fills the rule list. */
    private void check() {
        String text = editor.getText();
        List<RewriteProblem> problems = RewriteRules.problems(text);
        editor.area.removeAllLineHighlights();
        if (problems.isEmpty()) {
            problem.setText("");
            problem.setVisible(false);
        } else {
            RewriteProblem p = problems.get(0);
            try {
                editor.area.addLineHighlight(Math.min(p.line(), editor.area.getLineCount() - 1), PROBLEM_LINE);
            } catch (javax.swing.text.BadLocationException ignored) {
                // the line is clamped to the document
            }
            problem.setText(message(ctx, p));
            problem.setPreferredSize(null); // measured again for the new text
            Dialogs.fixWidth(problem, halfWidth);
            problem.setVisible(true);
        }
        problem.revalidate();
        fillList(text, problems.isEmpty());
    }

    private void apply() {
        String next = editor.getText();
        List<RewriteProblem> problems = RewriteRules.problems(next);
        if (!problems.isEmpty()) {
            editor.goTo(problems.get(0).line(), 0);
            error(status, message(ctx, problems.get(0)));
            return;
        }
        if (!ctx.saveSettings(s -> s.rewrite.rules = next)) return;
        saved = next;
        draft = null;
        ctx.fireSettingsChanged(); // puts the rules in force (RewriteControls)
        ok(status, ctx.m(ctx.settings(st -> st.rewrite.enabled) ? "app.rewrite.applied" : "app.rewrite.applied.off"));
        check();
    }

    /** "Line N: why" for one of oe-proxy's problem codes. */
    static String message(AppContext ctx, RewriteProblem p) {
        String why = ctx.m("app.rewrite.problem." + p.code(), p.detail() == null ? "" : p.detail());
        return ctx.m("app.proxy.problem.line", String.valueOf(p.line() + 1), why);
    }

    // ── Rule list ───────────────────────────────────────────────

    private void fillList(String text, boolean valid) {
        list.removeAll();
        RewriteRules rules = valid ? Rewrite.parseOrNone(text) : RewriteRules.NONE;
        if (!valid || rules.rules().isEmpty()) {
            listNote.setText(ctx.m(valid ? "app.rewrite.list.none" : "app.rewrite.list.invalid"));
            javax.swing.text.SimpleAttributeSet center = new javax.swing.text.SimpleAttributeSet();
            javax.swing.text.StyleConstants.setAlignment(center, javax.swing.text.StyleConstants.ALIGN_CENTER);
            listNote.getStyledDocument().setParagraphAttributes(0, listNote.getDocument().getLength(), center, false);
            listNote.setPreferredSize(null);
            // Narrower than the box, so a wrapped note keeps a margin from the frame.
            Dialogs.fixWidth(listNote, halfWidth - RIGHT_INSET - NOTE_MARGIN);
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
            String switched = Rewrite.withEnabled(text, index, !r.enabled());
            if (switched == null) {
                sw.setEnabled(false);
                sw.setToolTipText(ctx.m("app.rewrite.list.flow"));
            } else {
                sw.onChange(on -> setEnabled(index, on));
            }
            c.gridy = i * 2;
            c.gridx = 0;
            c.anchor = GridBagConstraints.WEST;
            c.weightx = 0;
            c.fill = GridBagConstraints.NONE;
            c.insets = new Insets(Ui.px(6), Ui.px(4), 0, Ui.px(10));
            list.add(sw, c);

            JLabel name = new JLabel(r.label());
            name.putClientProperty("html.disable", Boolean.TRUE);
            name.setFont(Ui.font(Font.BOLD, 12.5f));
            name.setForeground(r.enabled() ? Ui.TEXT : Ui.MUTED);
            name.setMinimumSize(new Dimension(0, name.getPreferredSize().height));
            c.gridx = 1;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.insets = new Insets(Ui.px(6), 0, 0, Ui.px(8));
            list.add(name, c);

            Component action = Box.createRigidArea(new Dimension(1, 1));
            if (r.enabled() && !reached && !r.host().startsWith("*.")) {
                action = Ui.iconButton("lock-open", ctx.m("app.rewrite.list.add.ssl"), false, () -> {
                    addSslDomain.accept(r.host());
                    // The SSL proxy is applied in the background; the list catches up then.
                    Timer t = new Timer(600, e -> check());
                    t.setRepeats(false);
                    t.start();
                });
            }
            c.gridx = 2;
            c.weightx = 0;
            c.fill = GridBagConstraints.NONE;
            c.anchor = GridBagConstraints.EAST;
            c.insets = new Insets(Ui.px(6), 0, 0, Ui.px(4));
            list.add(action, c);

            String where = r.host() + (r.paths().equals(List.of("/**")) ? "" : " " + String.join(", ", r.paths()))
                    + (r.methods().isEmpty() ? "" : "  " + String.join(", ", r.methods()))
                    + (r.mock() ? "  " + ctx.m("app.rewrite.list.mock") : "");
            JLabel detail = new JLabel(r.enabled() && !reached ? where + "  —  " + ctx.m("app.rewrite.list.unreached") : where);
            detail.putClientProperty("html.disable", Boolean.TRUE);
            detail.setFont(Ui.mono(11.5f));
            detail.setForeground(r.enabled() && !reached ? new Color(0xb8860b) : Ui.MUTED);
            detail.setToolTipText(Ui.plain(detail.getText()));
            detail.setMinimumSize(new Dimension(0, detail.getPreferredSize().height));
            c.gridy = i * 2 + 1;
            c.gridx = 1;
            c.gridwidth = 2;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.anchor = GridBagConstraints.WEST;
            c.insets = new Insets(Ui.px(2), 0, Ui.px(6), Ui.px(4));
            list.add(detail, c);
            c.gridwidth = 1;
        }
        // Takes the rest of the height, so a few rows start at the top.
        c.gridy = all.size() * 2;
        c.gridx = 0;
        c.gridwidth = 3;
        c.weightx = 0;
        c.weighty = 1;
        c.fill = GridBagConstraints.NONE;
        list.add(Box.createGlue(), c);
        ((CardLayout) listCards.getLayout()).show(listCards, "list");
        list.revalidate();
        list.repaint();
    }

    /** Writes the rule's {@code enabled} into the text (applied with the rest by Apply). */
    private void setEnabled(int index, boolean on) {
        String text = editor.getText();
        String next = Rewrite.withEnabled(text, index, on);
        if (next == null || next.equals(text)) return;
        int caret = editor.area.getCaretPosition();
        // Through the document, so Ctrl+Z takes it back.
        editor.area.replaceRange(next, 0, text.length());
        editor.area.setCaretPosition(Math.min(caret, next.length()));
        check();
    }
}
