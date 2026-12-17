package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.proxy.TextFilter;
import tricatch.oehostsapp.store.Settings;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.PatternSyntaxException;

/**
 * The Network tab's search over the SSL proxy's rows: what is typed and the conditions kept.
 * <ul>
 *   <li>The navbar group {@code [where | expression | funnel | ⌄]}: Enter or the funnel (green while
 *   conditions filter) keeps what is typed as a condition. There is no off switch: the search filters while there is a condition, and the ×
 *   of the chips or of the strip leaves none.</li>
 *   <li>Two histories, kept in the settings: a click in the empty field (or Down) lists the single
 *   conditions entered, one fills the selector and the field again; the ⌄ after + lists the condition
 *   sets that filtered the rows (whatever they found), one entry a search, one restores its
 *   conditions and AND/OR.</li>
 *   <li>The strip above the table: the kept conditions as chips, joined all by AND or all by OR
 *   (one switch), what is being typed as a dashed chip (it applies while typing), the count of
 *   rows that match and "clear all".</li>
 * </ul>
 * The screen does the matching ({@link #conditions}, {@link #matchAll}) and is told of every change.
 * The state is static, so a rebuild of the window keeps it. Not saved.
 */
final class SearchConditions {

    /** Where a condition looks: the selector's items, in order. */
    static final int URL = 0, REQUEST = 1, RESPONSE = 2, ANY = 3;
    /** Where a condition looks, as saved in the settings and named in the messages. */
    private static final String[] WHERE = {"url", "req", "res", "any"};
    /** What is typed applies this long after the last key. */
    private static final int TYPE_DELAY_MS = 250;
    private static final Color SLOW_TEXT = new Color(0xb8860b);

    record Condition(int where, String text, TextFilter filter) {}

    private static final List<Condition> kept = new ArrayList<>();
    private static boolean all = true;
    private static String typedText = "";
    private static int typedWhere = URL;
    /** The last valid expression typed (a bad one keeps it), or null. */
    private static TextFilter typedFilter;
    /** The set history's entry the kept conditions are (see {@link #applied}), or null before the first. */
    private static String setId;

    private final AppContext ctx;
    private final Runnable changed;
    private final JComboBox<String> where = Ui.navGroupInput(Ui.combo());
    private final JTextField field = Ui.navGroupInput(new JTextField(typedText));
    private final JButton add = Ui.navPairButton(null, this::keep);
    private final JButton sets = Ui.navPairButton(null, this::openSets);
    private final JPanel group;
    private final JPanel strip = new JPanel(new BorderLayout());
    private final JPanel chips = new JPanel(new WrapLayout(FlowLayout.CENTER, Ui.px(6), Ui.px(3)));
    private final JLabel count = new JLabel();
    private final JLabel slow = new JLabel();
    private final Timer typing = new Timer(TYPE_DELAY_MS, e -> typed(true));
    /** The message of a bad expression in the field, or null. */
    private String bad;
    /** The settings' histories, newest first: condition sets that filtered, single conditions entered. */
    private final List<Settings.SearchSet> history;
    private final List<Settings.SearchCondition> singles;
    private final JPopupMenu historyMenu = new JPopupMenu();
    {
        // Not focusable: the field keeps the keyboard while the history is open, so typing goes on.
        historyMenu.setFocusable(false);
    }

    SearchConditions(AppContext ctx, Runnable changed) {
        this.ctx = ctx;
        this.changed = changed;
        history = new ArrayList<>(ctx.settings(st -> st.monitor.searchHistory));
        singles = new ArrayList<>(ctx.settings(st -> st.monitor.searchConditionHistory));
        // Entries saved in another form (an older version's names) are left out, and go at the next save.
        history.removeIf(set -> set.conditions == null || set.conditions.isEmpty()
                || conditionsOf(set).size() != set.conditions.size());
        singles.removeIf(c -> conditionOf(c) == null);
        typing.setRepeats(false);
        for (String w : WHERE) where.addItem(ctx.m("app.monitor.search.target." + w));
        where.setSelectedIndex(typedWhere);
        where.addActionListener(e -> typed(false));
        where.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
            // The field takes the keys for the open list (see the arrows below).
            public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) { field.requestFocusInWindow(); }
            public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) { }
            public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) { }
        });
        field.putClientProperty("JTextField.placeholderText", ctx.m("app.monitor.search.hint"));
        field.getDocument().addDocumentListener(new DocumentListener() {
            // Typing closes the history: what is typed is the search now.
            public void insertUpdate(DocumentEvent e) { historyMenu.setVisible(false); typing.restart(); }
            public void removeUpdate(DocumentEvent e) { typing.restart(); }
            public void changedUpdate(DocumentEvent e) { typing.restart(); }
        });
        // While a history is open the field keeps the keyboard (see historyMenu), so the arrows,
        // Enter and Esc work the history from here.
        // The selector never takes the focus either, so the same keys work it while its list is open.
        key(KeyEvent.VK_ENTER, "keep", () -> {
            if (where.isPopupVisible()) where.hidePopup();
            else if (!chooseInMenu()) keep();
        });
        key(KeyEvent.VK_ESCAPE, "clear", () -> {
            if (where.isPopupVisible()) where.hidePopup();
            else if (historyMenu.isVisible()) historyMenu.setVisible(false);
            else field.setText("");
        });
        key(KeyEvent.VK_DOWN, "history", () -> {
            if (where.isPopupVisible()) moveWhere(1);
            else if (historyMenu.isVisible()) moveInMenu(1);
            else openSingles();
        });
        key(KeyEvent.VK_UP, "history-up", () -> {
            if (where.isPopupVisible()) moveWhere(-1);
            else if (historyMenu.isVisible()) moveInMenu(-1);
        });
        field.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mousePressed(java.awt.event.MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && field.getText().isEmpty()) openSingles();
            }
        });
        // Backspace in an empty field takes the last condition back, as in a tag input.
        key(KeyEvent.VK_BACK_SPACE, "remove-last", () -> {
            if (field.getText().isEmpty() && !kept.isEmpty()) edit(kept.size() - 1);
            else if (field.getCaretPosition() > 0 || field.getSelectedText() != null) {
                field.getActionMap().get(javax.swing.text.DefaultEditorKit.deletePrevCharAction)
                        .actionPerformed(new java.awt.event.ActionEvent(field, 0, null));
            }
        });
        add.setToolTipText(ctx.m("app.monitor.search.add"));
        sets.setIcon(Ui.icon("chevron-down", 15, Ui.NAV_ICON));
        sets.setRolloverIcon(Ui.icon("chevron-down", 15, Ui.NAV_ICON_HOVER));
        sets.setDisabledIcon(Ui.icon("chevron-down", 15, Ui.NAV_ICON_DISABLED));
        sets.setToolTipText(ctx.m("app.monitor.search.sets"));
        sets.setPreferredSize(new Dimension(Ui.px(26), Ui.px(28)));

        int h = Ui.px(28);
        // One size smaller than the field, with less room around the text and the arrow.
        where.setFont(Ui.font(Font.PLAIN, 11.5f));
        where.putClientProperty("FlatLaf.style", "borderWidth:0; focusWidth:0; innerFocusWidth:0; arc:0; "
                + "buttonBackground:#00000000; buttonSeparatorWidth:0; padding:0,10,0,0; minimumWidth:0");
        where.setPreferredSize(new Dimension(where.getPreferredSize().width, h));
        // Only the field narrows when the navbar has no room for more.
        field.setPreferredSize(new Dimension(Ui.px(230), h));
        field.setMinimumSize(new Dimension(Ui.px(80), h));
        field.setMaximumSize(new Dimension(Ui.px(230), h));
        for (JComponent c : new JComponent[]{where, add, sets}) {
            c.setMinimumSize(c.getPreferredSize());
            c.setMaximumSize(c.getPreferredSize());
        }
        group = Ui.navGroup(where, field, add, sets);

        chips.setOpaque(false);
        count.setFont(Ui.font(Font.PLAIN, 12f));
        count.setForeground(Ui.MUTED);
        count.setToolTipText(ctx.m("app.monitor.search.count.tip"));
        slow.setFont(Ui.font(Font.PLAIN, 12f));
        slow.setForeground(SLOW_TEXT);
        slow.setText(ctx.m("app.monitor.search.slow.short"));
        slow.setToolTipText(ctx.m("app.monitor.search.slow"));
        slow.setVisible(false);
        JButton clear = Ui.iconButton("x", ctx.m("app.monitor.search.clear"), true, this::clearAll);
        clear.setPreferredSize(new Dimension(Ui.px(22), Ui.px(22)));
        // Centered on the strip's height, which the chips' row sets.
        JPanel right = new JPanel(new GridBagLayout());
        right.setOpaque(false);
        GridBagConstraints rg = new GridBagConstraints();
        rg.insets = new Insets(0, Ui.px(10), 0, 0);
        right.add(slow, rg);
        right.add(count, rg);
        right.add(clear, rg);
        strip.setBackground(Ui.META_BG);
        strip.setBorder(new CompoundBorder(new MatteBorder(0, 0, 1, 0, Ui.BORDER), Ui.pad(1, 6, 1, 4)));
        // As wide as the right side, so the chips are centered on the whole strip.
        JPanel left = new JPanel() {
            @Override
            public Dimension getPreferredSize() {
                return new Dimension(right.getPreferredSize().width, 1);
            }
        };
        left.setOpaque(false);
        strip.add(left, BorderLayout.WEST);
        strip.add(chips, BorderLayout.CENTER);
        strip.add(right, BorderLayout.EAST);
        typed(false); // what was kept from before a rebuild
    }

    /** The navbar group. */
    JComponent navGroup() {
        return group;
    }

    /** The strip of conditions, for above the table; shown only while there is a condition. */
    JComponent strip() {
        return strip;
    }

    /** Whether the search narrows the rows. */
    boolean active() {
        return !conditions().isEmpty();
    }

    /** The kept conditions and, last, what is being typed. */
    List<Condition> conditions() {
        List<Condition> out = new ArrayList<>(kept);
        if (typedFilter != null) out.add(new Condition(typedWhere, typedText.strip(), typedFilter));
        return out;
    }

    /** Every condition must match (AND), else one is enough (OR). */
    boolean matchAll() {
        return all;
    }

    /** The rows that match, and whether a row was left out for taking too long. */
    void showResult(int matched, boolean tooSlow) {
        count.setText(ctx.m("app.monitor.search.count", matched));
        count.setVisible(active());
        slow.setVisible(tooSlow && active());
    }

    void stop() {
        typing.stop();
    }

    // ── Changes ─────────────────────────────────────────────────

    /**
     * Takes in what the field and the selector hold. {@code byTyping}: the text changed (the screen
     * filters again even when the search reads the same). A bad expression keeps the last good one
     * and shows red.
     */
    private void typed(boolean byTyping) {
        typing.stop();
        String text = field.getText();
        int w = where.getSelectedIndex();
        TextFilter f = typedFilter;
        bad = null;
        try {
            f = TextFilter.parse(text);
        } catch (PatternSyntaxException e) {
            bad = e.getDescription();
        }
        boolean same = w == typedWhere && String.valueOf(f).equals(String.valueOf(typedFilter));
        typedText = text;
        typedWhere = w;
        typedFilter = f;
        show();
        if (!same || byTyping) applied();
    }

    /** Enter or +: what is typed becomes a kept condition, and the field is empty for the next. */
    private void keep() {
        typing.stop();
        typed(false);
        if (typedFilter == null || bad != null) return;
        kept.add(new Condition(typedWhere, typedText.strip(), typedFilter));
        pushed(singles, new Settings.SearchCondition(WHERE[typedWhere], typedText.strip()));
        saveSingles();
        typedFilter = null;
        field.setText(""); // its event would only find nothing changed
        typing.stop();
        typedText = "";
        show();
        applied();
    }

    /** A chip clicked (or Backspace): its condition goes back to the field to be changed. */
    private void edit(int index) {
        Condition c = kept.remove(index);
        if (typedFilter != null && bad == null) kept.add(index, new Condition(typedWhere, typedText.strip(), typedFilter));
        where.setSelectedIndex(c.where()); // fires typed(false), with the old text: no matter
        field.setText(c.text());
        typing.stop();
        typedText = c.text();
        typedWhere = c.where();
        typedFilter = c.filter();
        bad = null;
        field.requestFocusInWindow();
        field.selectAll();
        show();
        applied();
    }

    private void remove(int index) {
        kept.remove(index);
        show();
        applied();
    }

    private void clearAll() {
        kept.clear();
        field.setText("");
        typing.stop();
        typedText = "";
        typedFilter = null;
        bad = null;
        show();
        applied();
    }

    private void switchMode() {
        all = !all;
        show();
        applied();
    }

    // ── History ─────────────────────────────────────────────────

    /**
     * The search changed: the screen filters again, and the kept conditions, as they now filter
     * (whatever they find), are saved in the set history. What is being typed is not part
     * of it. One search is one entry, by its id: it starts with the first condition and ends when the
     * conditions are cleared, and every change in between (a condition added or removed, AND/OR)
     * updates that entry. A set restored from the history goes on as that entry.
     */
    private void applied() {
        changed.run();
        if (kept.isEmpty()) {
            setId = null; // the next condition starts another search
            return;
        }
        if (setId == null) setId = java.util.UUID.randomUUID().toString();
        Settings.SearchSet now = new Settings.SearchSet(setId, all, saved(kept));
        if (!history.isEmpty() && setId.equals(history.get(0).id) && same(history.get(0), now)) return; // nothing to save
        pushed(history, now);
        saveHistory();
    }

    /**
     * {@code history} with {@code now} at the top: it replaces the entry of the same id, and any
     * other entry of the same conditions and AND/OR (no two entries alike).
     */
    static void pushed(List<Settings.SearchSet> history, Settings.SearchSet now) {
        history.removeIf(h -> java.util.Objects.equals(h.id, now.id) || same(h, now));
        history.add(0, now);
        while (history.size() > Settings.Monitor.SEARCH_HISTORY_MAX) history.remove(history.size() - 1);
    }

    /** {@code singles} with {@code now} at the top: the same one moves up. */
    static void pushed(List<Settings.SearchCondition> singles, Settings.SearchCondition now) {
        singles.removeIf(c -> java.util.Objects.equals(c.where, now.where) && java.util.Objects.equals(c.text, now.text));
        singles.add(0, now);
        while (singles.size() > Settings.Monitor.SEARCH_HISTORY_MAX) singles.remove(singles.size() - 1);
    }

    private void saveHistory() {
        List<Settings.SearchSet> copy = new ArrayList<>(history);
        ctx.saveSettings(st -> st.monitor.searchHistory = copy);
        sets.setEnabled(!history.isEmpty());
    }

    private void saveSingles() {
        List<Settings.SearchCondition> copy = new ArrayList<>(singles);
        ctx.saveSettings(st -> st.monitor.searchConditionHistory = copy);
    }

    private static List<Settings.SearchCondition> saved(List<Condition> cs) {
        List<Settings.SearchCondition> out = new ArrayList<>();
        for (Condition c : cs) out.add(new Settings.SearchCondition(WHERE[c.where()], c.text()));
        return out;
    }

    private static boolean same(Settings.SearchSet a, Settings.SearchSet b) {
        return a.all == b.all && a.conditions.size() == b.conditions.size() && startsWith(a.conditions, b.conditions);
    }

    /** Whether {@code list} begins with every condition of {@code head}, in order. */
    private static boolean startsWith(List<Settings.SearchCondition> list, List<Settings.SearchCondition> head) {
        if (head.size() > list.size()) return false;
        for (int i = 0; i < head.size(); i++) {
            Settings.SearchCondition a = list.get(i), b = head.get(i);
            if (!java.util.Objects.equals(a.where, b.where) || !java.util.Objects.equals(a.text, b.text)) return false;
        }
        return true;
    }

    /** The conditions of a history entry that still read (a bad or unknown one is left out). */
    private static List<Condition> conditionsOf(Settings.SearchSet set) {
        List<Condition> out = new ArrayList<>();
        for (Settings.SearchCondition c : set.conditions) {
            Condition read = conditionOf(c);
            if (read != null) out.add(read);
        }
        return out;
    }

    /** A saved condition as one to search with, or null when it no longer reads. */
    private static Condition conditionOf(Settings.SearchCondition c) {
        int w = java.util.Arrays.asList(WHERE).indexOf(c.where);
        if (w < 0 || c.text == null) return null;
        try {
            TextFilter f = TextFilter.parse(c.text);
            return f == null ? null : new Condition(w, c.text, f);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    /** The single conditions under the field, as wide as it: one fills the selector and the field again. */
    private void openSingles() {
        if (singles.isEmpty() || !field.isShowing()) return;
        historyMenu.removeAll();
        for (Settings.SearchCondition sc : singles) {
            Condition c = conditionOf(sc);
            if (c == null) continue;
            historyMenu.add(entry(label(c), () -> fill(c), () -> {
                singles.remove(sc);
                saveSingles();
                reopen(this::openSingles);
            }));
        }
        footer(() -> {
            singles.clear();
            saveSingles();
        });
        showMenu(field);
    }

    /** The condition sets under the group, as wide as it: one restores its conditions and AND/OR. */
    private void openSets() {
        if (history.isEmpty()) return;
        historyMenu.removeAll();
        for (Settings.SearchSet set : history) {
            List<Condition> cs = conditionsOf(set);
            if (cs.isEmpty()) continue;
            StringBuilder b = new StringBuilder();
            for (Condition c : cs) b.append(b.length() > 0 ? (set.all ? "  AND  " : "  OR  ") : "").append(label(c));
            historyMenu.add(entry(b.toString(), () -> restore(set, cs), () -> {
                history.remove(set);
                saveHistory();
                reopen(this::openSets);
            }));
        }
        footer(() -> {
            history.clear();
            saveHistory();
        });
        field.requestFocusInWindow(); // the arrows and Enter work the history from the field
        showMenu(group);
    }

    private String label(Condition c) {
        return ctx.m("app.monitor.search.target." + WHERE[c.where()]) + " " + c.text();
    }

    /** The history right under {@code anchor} and exactly as wide; a line too long ends in "...". */
    private void showMenu(JComponent anchor) {
        historyMenu.setPopupSize(null);
        int height = historyMenu.getPreferredSize().height;
        historyMenu.setPopupSize(anchor.getWidth(), height);
        historyMenu.show(anchor, 0, anchor.getHeight());
    }

    /** ↓ or ↑ while the selector's list is open: the next or previous place, stopping at the ends. */
    private void moveWhere(int step) {
        int next = Math.max(0, Math.min(where.getItemCount() - 1, where.getSelectedIndex() + step));
        if (next != where.getSelectedIndex()) where.setSelectedIndex(next);
    }

    /** The lines of the open history a key can go to: the entries, then "clear all". */
    private List<JMenuItem> menuItems() {
        List<JMenuItem> items = new ArrayList<>();
        for (Component c : historyMenu.getComponents()) if (c instanceof JMenuItem i) items.add(i);
        return items;
    }

    private JMenuItem selectedInMenu() {
        MenuElement[] path = MenuSelectionManager.defaultManager().getSelectedPath();
        return path.length > 0 && path[path.length - 1] instanceof JMenuItem i && i.getParent() == historyMenu ? i : null;
    }

    /** ↓ or ↑ in the open history: the next or previous line is selected, round at the ends. */
    private void moveInMenu(int step) {
        List<JMenuItem> items = menuItems();
        if (items.isEmpty()) return;
        int at = items.indexOf(selectedInMenu());
        int next = at < 0 ? (step > 0 ? 0 : items.size() - 1) : Math.floorMod(at + step, items.size());
        JMenuItem item = items.get(next);
        MenuSelectionManager.defaultManager().setSelectedPath(new MenuElement[]{historyMenu, item});
        item.scrollRectToVisible(new Rectangle(item.getSize()));
    }

    /** Enter in the open history: the selected line is chosen (never its ×). False when none is. */
    private boolean chooseInMenu() {
        if (!historyMenu.isVisible()) return false;
        JMenuItem item = selectedInMenu();
        if (item == null || !(item.getClientProperty(CHOOSE) instanceof Runnable choose)) return false;
        historyMenu.setVisible(false);
        choose.run();
        return true;
    }

    /** The client property of a history line: what choosing it with the keyboard does. */
    private static final String CHOOSE = "oehostsapp.history.choose";

    private void reopen(Runnable open) {
        historyMenu.setVisible(false);
        open.run();
    }

    private void footer(Runnable clearAll) {
        historyMenu.addSeparator();
        String label = ctx.m("app.monitor.search.history.clear");
        Font font = Ui.font(Font.PLAIN, 12f);
        // Painted like the entries (see entry): the text starts where theirs does, not after the
        // room a menu item keeps for an icon.
        JMenuItem clear = new JMenuItem() {
            @Override
            public Dimension getPreferredSize() {
                return new Dimension(0, getFontMetrics(font).getHeight() + Ui.px(10));
            }

            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setFont(font);
                g2.setColor(isArmed() ? Ui.TEXT : Ui.MUTED);
                FontMetrics fm = g2.getFontMetrics();
                g2.drawString(label, Ui.px(10), (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
                g2.dispose();
            }
        };
        clear.putClientProperty("FlatLaf.style", "selectionBackground:" + hex(Ui.BC100));
        clear.addActionListener(e -> clearAll.run());
        clear.putClientProperty(CHOOSE, clearAll);
        historyMenu.add(clear);
    }

    /**
     * One history line: the text (as typed, never markup, cut with "..." to the menu's width) and an ×
     * at the end; a click on the × forgets the entry, anywhere else chooses it. Both are painted by
     * the item itself rather than held as child components, so the whole line is one menu item to
     * the mouse and highlights the way menu items do.
     */
    private JMenuItem entry(String label, Runnable choose, Runnable forget) {
        Icon x = Ui.icon("x", 13, Ui.MUTED);
        Icon xHot = Ui.icon("x", 13, Ui.DANGER);
        int xw = Ui.px(26);
        // Its own font, not the item's: the look and feel may set the item's when the menu first shows.
        Font mono = Ui.mono(12f);
        JMenuItem item = new JMenuItem() {
            /** Where the mouse is over the line, or -1 when it is not. */
            int mouseX = -1;

            boolean onX(int at) {
                return at >= getWidth() - xw;
            }

            @Override
            protected void processMouseEvent(java.awt.event.MouseEvent e) {
                mouseX = e.getID() == java.awt.event.MouseEvent.MOUSE_EXITED ? -1 : e.getX();
                repaint();
                super.processMouseEvent(e);
            }

            @Override
            protected void processMouseMotionEvent(java.awt.event.MouseEvent e) {
                mouseX = e.getX();
                repaint();
                super.processMouseMotionEvent(e);
            }

            @Override
            protected void fireActionPerformed(java.awt.event.ActionEvent e) {
                if (mouseX >= 0 && onX(mouseX)) forget.run();
                else choose.run();
            }

            @Override
            public String getToolTipText(java.awt.event.MouseEvent e) {
                return onX(e.getX()) ? ctx.m("app.monitor.search.history.remove") : "<html>" + tipLines(label) + "</html>";
            }

            @Override
            public Dimension getPreferredSize() {
                // As narrow as asked: the menu is given the width of what it opens under.
                FontMetrics fm = getFontMetrics(mono);
                return new Dimension(0, fm.getHeight() + Ui.px(10));
            }

            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g); // the background, highlighted while the mouse is on the line
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setFont(mono);
                g2.setColor(Ui.TEXT);
                FontMetrics fm = g2.getFontMetrics();
                int left = Ui.px(10);
                int room = getWidth() - left - xw - Ui.px(4);
                g2.drawString(cut(label, fm, room), left, (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
                Icon icon = mouseX >= 0 && onX(mouseX) ? xHot : x;
                icon.paintIcon(this, g2, getWidth() - xw + (xw - icon.getIconWidth()) / 2,
                        (getHeight() - icon.getIconHeight()) / 2);
                g2.dispose();
            }
        };
        item.putClientProperty("FlatLaf.style", "selectionBackground:" + hex(Ui.BC100));
        item.setToolTipText(""); // turns the tooltip on; getToolTipText gives the text
        item.putClientProperty(CHOOSE, choose);
        return item;
    }

    private static String hex(Color c) {
        return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }

    /** {@code text} as it fits in {@code room} pixels, cut with "..." when it does not. */
    private static String cut(String text, FontMetrics fm, int room) {
        if (fm.stringWidth(text) <= room) return text;
        int n = text.length();
        while (n > 0 && fm.stringWidth(text.substring(0, n) + "...") > room) n--;
        return text.substring(0, n) + "...";
    }

    /** A single condition chosen: back in the selector and the field, to be changed or kept with Enter. */
    private void fill(Condition c) {
        where.setSelectedIndex(c.where());
        field.setText(c.text());
        field.requestFocusInWindow();
        field.setCaretPosition(field.getText().length());
    }

    /** A history entry chosen: its conditions and AND/OR replace the kept ones. */
    /** The search as it stands, for the MCP tools: the kept conditions, AND/OR, what is being typed (or null), its history entry. */
    record State(boolean all, List<Settings.SearchCondition> kept, Settings.SearchCondition typing, String historyId) {}

    State state() {
        Settings.SearchCondition typing = typedFilter == null ? null
                : new Settings.SearchCondition(WHERE[typedWhere], typedText.strip());
        return new State(all, saved(kept), typing, kept.isEmpty() ? null : setId);
    }

    /**
     * Replaces the search (the MCP tools): {@code cs} become the kept conditions, joined by AND
     * ({@code all}) or OR, and what was being typed goes. {@code historyId}: the history entry this
     * goes on as, or null for a new search. No conditions clear the search. Each must read (see
     * {@link TextFilter#parse}); one that does not throws, and nothing changes.
     */
    void replace(List<Settings.SearchCondition> cs, boolean all, String historyId) {
        List<Condition> read = new ArrayList<>();
        for (Settings.SearchCondition c : cs) {
            Condition r = conditionOf(c);
            if (r == null) throw new IllegalArgumentException(c.where + " " + c.text);
            read.add(r);
        }
        historyMenu.setVisible(false);
        Settings.SearchSet set = new Settings.SearchSet(historyId, all, cs);
        setId = null; // a new search, unless restore takes the entry's id
        restore(set, read);
    }

    /** Where a condition can look, as the MCP tools and the settings name it. */
    static List<String> places() {
        return List.of(WHERE);
    }

    private void restore(Settings.SearchSet set, List<Condition> cs) {
        kept.clear();
        kept.addAll(cs);
        all = set.all;
        setId = set.id;
        field.setText("");
        typing.stop();
        typedText = "";
        typedFilter = null;
        bad = null;
        show();
        applied();
    }

    // ── Look ────────────────────────────────────────────────────

    private void show() {
        // The funnel adds a condition, and is green while conditions filter.
        add.setIcon(Ui.icon("funnel", 15, active() ? Ui.BC700 : Ui.NAV_ICON));
        add.setRolloverIcon(Ui.icon("funnel", 15, active() ? Ui.BC700 : Ui.NAV_ICON_HOVER));
        // Green also while there is nothing to add (the field empty): the conditions still filter.
        add.setDisabledIcon(Ui.icon("funnel", 15, active() ? Ui.BC700 : Ui.NAV_ICON_DISABLED));
        // Always the filled (white) group, so it reads as a field.
        group.putClientProperty(Ui.NAV_ON, true);
        group.repaint();
        add.setEnabled(typedFilter != null && bad == null);
        sets.setEnabled(!history.isEmpty());
        field.setForeground(bad != null ? Ui.DANGER : Ui.TEXT);
        field.setToolTipText(bad != null ? ctx.m("app.monitor.search.bad", bad)
                : ctx.m("app.monitor.search.tip." + WHERE[where.getSelectedIndex()]));

        chips.removeAll();
        List<Condition> cs = conditions();
        for (int i = 0; i < cs.size(); i++) {
            if (i > 0) chips.add(joiner());
            chips.add(chip(cs.get(i), i < kept.size() ? i : -1));
        }
        strip.setVisible(!cs.isEmpty());
        if (!active()) {
            count.setVisible(false);
            slow.setVisible(false);
        }
        strip.revalidate();
        strip.repaint();
    }

    /**
     * AND / OR between two conditions, shown once there is a second one. Every condition is joined
     * the same way, so a click on any of them switches them all.
     */
    private JComponent joiner() {
        JButton b = textButton(all ? "AND" : "OR", this::switchMode);
        b.setFont(Ui.font(Font.BOLD, 11f));
        b.setForeground(Ui.BC700);
        b.setToolTipText(ctx.m(all ? "app.monitor.search.mode.and" : "app.monitor.search.mode.or"));
        // A toolbar button: no fill at rest, a light green one under the mouse.
        b.putClientProperty("JButton.buttonType", "toolBarButton");
        b.putClientProperty("FlatLaf.style", "arc:6; margin:1,6,1,6; toolbar.hoverBackground:#dff2b8; toolbar.pressedBackground:#a8d878");
        b.setContentAreaFilled(true);
        return b;
    }

    /** One condition: where, the expression and, for a kept one, ×; {@code index} -1 for what is being typed. */
    private JComponent chip(Condition c, int index) {
        boolean draft = index < 0;
        // GridBag: the name and the expression (another font) on one baseline, × centered.
        JPanel p = new JPanel(new GridBagLayout()) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth() - 1, h = getHeight() - 1;
                // A kept condition is a white chip with a faint line, the one being typed only a dashed line.
                if (!draft) {
                    g2.setColor(Color.WHITE);
                    g2.fillRoundRect(0, 0, w, h, Ui.px(12), Ui.px(12));
                }
                g2.setColor(draft ? Ui.BC300 : Ui.BC100);
                if (draft) g2.setStroke(new BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, new float[]{3f, 3f}, 0f));
                g2.drawRoundRect(0, 0, w, h, Ui.px(12), Ui.px(12));
                g2.dispose();
            }
        };
        p.setOpaque(false);
        p.setBorder(Ui.pad(1, 6, 1, draft ? 8 : 2));
        JLabel name = new JLabel(ctx.m("app.monitor.search.target." + WHERE[c.where()]));
        name.setFont(Ui.font(Font.BOLD, 11.5f));
        name.setForeground(Ui.MUTED);
        JLabel text = new JLabel(c.text());
        text.putClientProperty("html.disable", Boolean.TRUE); // typed by the user, shown as is
        text.setFont(Ui.mono(12f));
        text.setForeground(draft ? Ui.MUTED : Ui.TEXT);
        // A long expression is cut ("...") so the chip keeps its name and × on the strip; the
        // tooltip shows the whole of it.
        FontMetrics fm = text.getFontMetrics(text.getFont());
        boolean cut = fm.stringWidth(c.text()) > Ui.px(CHIP_TEXT_MAX);
        if (cut) text.setText(cut(c.text(), fm, Ui.px(CHIP_TEXT_MAX)));
        GridBagConstraints g = new GridBagConstraints();
        g.anchor = GridBagConstraints.BASELINE; // the name and the expression on one text line
        p.add(name, g);
        g.insets = new Insets(0, Ui.px(6), 0, 0);
        p.add(text, g);
        g.anchor = GridBagConstraints.CENTER;
        if (draft) {
            p.setToolTipText(chipTip(c, cut, "app.monitor.search.chip.typing"));
        } else {
            JButton x = Ui.iconButton("x", ctx.m("app.monitor.search.chip.remove"), true, () -> remove(index));
            x.setPreferredSize(new Dimension(Ui.px(18), Ui.px(18)));
            g.insets = new Insets(0, Ui.px(2), 0, 0);
            p.add(x, g);
            p.setToolTipText(chipTip(c, cut, "app.monitor.search.chip.edit"));
            p.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            p.addMouseListener(new java.awt.event.MouseAdapter() {
                @Override
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) edit(index);
                }
            });
        }
        return p;
    }

    private static JButton textButton(String text, Runnable action) {
        JButton b = new JButton(text);
        b.setFont(Ui.font(Font.PLAIN, 12f));
        b.setForeground(Ui.MUTED);
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusable(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setMargin(new Insets(0, 0, 0, 0));
        b.addActionListener(e -> action.run());
        return b;
    }

    private void key(int code, String name, Runnable action) {
        field.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(code, 0), name);
        field.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                action.run();
            }
        });
    }

    /** The widest a chip's expression is shown, in unscaled pixels. */
    private static final int CHIP_TEXT_MAX = 360;
    /** The characters a line of a chip's tooltip holds. */
    private static final int TIP_LINE = 80;

    /** A chip's tooltip: the hint, after the whole expression when the chip shows it cut. */
    private String chipTip(Condition c, boolean cut, String hintKey) {
        String hint = ctx.m(hintKey);
        if (!cut) return hint;
        return "<html>" + tipLines(c.text()) + "<br><span style='color:#888'>" + Ui.esc(hint) + "</span></html>";
    }

    /** {@code text} escaped, in lines of a fixed length: a tooltip does not wrap a long run of text on its own. */
    private static String tipLines(String text) {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < text.length(); i += TIP_LINE) {
            if (i > 0) lines.append("<br>");
            lines.append(Ui.esc(text.substring(i, Math.min(text.length(), i + TIP_LINE))));
        }
        return lines.toString();
    }

    /** A FlowLayout that asks for the height of its wrapped lines, so the strip grows instead of cutting chips off. */
    @SuppressWarnings("serial") // a layout, never serialized
    static final class WrapLayout extends FlowLayout {
        WrapLayout(int align, int hgap, int vgap) {
            super(align, hgap, vgap);
        }

        @Override
        public Dimension preferredLayoutSize(Container target) {
            return size(target, true);
        }

        @Override
        public Dimension minimumLayoutSize(Container target) {
            Dimension d = size(target, false);
            d.width -= getHgap() + 1;
            return d;
        }

        private Dimension size(Container target, boolean preferred) {
            synchronized (target.getTreeLock()) {
                // The width the strip has (the table's), not the one the chips would like.
                Container sized = target;
                // Not laid out yet, the width may be 0 or below (the strip's 0 less its sides): no width.
                while (sized.getWidth() <= 0 && sized.getParent() != null) sized = sized.getParent();
                int width = sized.getWidth() <= 0 ? Integer.MAX_VALUE : sized.getWidth();
                Insets in = target.getInsets();
                int max = width - in.left - in.right - getHgap() * 2;
                Dimension d = new Dimension(0, 0);
                int rowW = 0, rowH = 0;
                for (Component c : target.getComponents()) {
                    if (!c.isVisible()) continue;
                    Dimension s = preferred ? c.getPreferredSize() : c.getMinimumSize();
                    if (rowW + s.width > max && rowW > 0) {
                        d.width = Math.max(d.width, rowW);
                        d.height += rowH + getVgap();
                        rowW = 0;
                        rowH = 0;
                    }
                    rowW += s.width + getHgap();
                    rowH = Math.max(rowH, s.height);
                }
                d.width = Math.max(d.width, rowW);
                d.height += rowH;
                d.width += in.left + in.right + getHgap() * 2;
                d.height += in.top + in.bottom + getVgap() * 2;
                return d;
            }
        }
    }
}
