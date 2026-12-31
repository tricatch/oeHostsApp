package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.proxy.Captured;
import tricatch.oehostsapp.proxy.EditedRequest;
import tricatch.oehostsapp.proxy.Rewrite;

import org.fife.ui.rsyntaxtextarea.SyntaxConstants;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;
import java.awt.*;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/**
 * Network → edit and send again, a dialog with a captured request to change: method, URL, headers and
 * body. What may be sent and what it is sent as is {@link EditedRequest}'s; the caller sends it.
 */
final class EditRequestDialog {

    private static final int BODY_WIDTH = 760;
    private static final int HEADERS_HEIGHT = 190, REQUEST_BODY_HEIGHT = 210;
    /** What the dialog's header and footer and the OS's bars need besides the body. */
    private static final int CHROME = 150;
    /** A longer text is not wrapped: laying out one very long wrapped line on every key is slow. */
    private static final int WRAP_LIMIT = 50_000;

    private final AppContext ctx;
    private final OeDialog dialog;
    private final EditedRequest from;
    private final JComboBox<String> method = Ui.combo();
    private final JTextField url;
    private final CodeEditor headers = new CodeEditor(null);
    private final CodeEditor body;
    private final JLabel problem = new JLabel(" ");
    private JButton send;
    private Captured result;

    /** Shows {@code x} for editing; returns the request to send, or null when it was cancelled. */
    static Captured show(AppContext ctx, Captured x) {
        EditRequestDialog[] made = {null};
        OeDialog.open(ctx, ctx.m("app.monitor.edit.title"), d -> {
            made[0] = new EditRequestDialog(ctx, d, EditedRequest.of(x));
            made[0].build();
        });
        // Modal: open returns once the dialog is closed.
        return made[0].result;
    }

    private EditRequestDialog(AppContext ctx, OeDialog dialog, EditedRequest from) {
        this.ctx = ctx;
        this.dialog = dialog;
        this.from = from;
        for (String m : RewriteWizard.METHODS) method.addItem(m);
        method.setEditable(true);
        method.setSelectedItem(from.method());
        url = Ui.formField(new JTextField(from.url()), "");
        url.setCaretPosition(0);
        headers.lineHighlighting(EditedRequest::validHeader);
        headers.setText(from.headers());
        wrap(headers, from.headers());
        boolean json = from.headers().toLowerCase(java.util.Locale.ROOT).matches("(?s).*content-type:[^\n]*json.*");
        body = new CodeEditor(json ? SyntaxConstants.SYNTAX_STYLE_JSON : null);
        body.setText(from.body());
        wrap(body, from.body());
    }

    private static void wrap(CodeEditor e, String text) {
        e.area.setLineWrap(text.length() <= WRAP_LIMIT);
    }

    private void build() {
        dialog.body(form());
        problem.setFont(Ui.font(Font.PLAIN, 12f));
        problem.setForeground(Ui.DANGER);
        dialog.footerLeft(problem);
        send = dialog.button(ctx.m("app.monitor.edit.send"), true, this::send);
        dialog.button(ctx.m("btn.cancel"), false, dialog::dispose);

        method.addActionListener(e -> refresh());
        if (method.getEditor().getEditorComponent() instanceof JTextComponent t) onChange(t);
        onChange(url);
        headers.onEdit(this::refresh);
        body.onEdit(this::refresh);
        refresh();
    }

    JComponent form() {
        JPanel line = new JPanel(new BorderLayout(Ui.px(8), 0));
        line.setOpaque(false);
        method.setPreferredSize(new Dimension(Ui.px(110), url.getPreferredSize().height));
        line.add(method, BorderLayout.WEST);
        line.add(url, BorderLayout.CENTER);

        JComponent headersBox = framed(headers.scroll);
        headersBox.setPreferredSize(Ui.dim(BODY_WIDTH, HEADERS_HEIGHT));
        JPanel top = new JPanel(new BorderLayout(0, Ui.px(6)));
        top.setOpaque(false);
        top.add(titled("app.monitor.edit.headers", "app.monitor.edit.headers.hint"), BorderLayout.NORTH);
        top.add(headersBox, BorderLayout.CENTER);

        JComponent bodyBox;
        if (from.kept() == null) {
            bodyBox = framed(body.scroll);
        } else {
            JLabel kept = new JLabel(ctx.m("app.monitor.edit.body.kept", from.kept().length), SwingConstants.CENTER);
            kept.setFont(Ui.font(Font.PLAIN, 12.5f));
            kept.setForeground(Ui.MUTED);
            JPanel p = new JPanel(new BorderLayout());
            p.setBackground(Color.WHITE);
            p.add(kept, BorderLayout.CENTER);
            bodyBox = framed(p);
        }
        bodyBox.setPreferredSize(Ui.dim(BODY_WIDTH, REQUEST_BODY_HEIGHT));
        JPanel bottom = new JPanel(new BorderLayout(0, Ui.px(6)));
        bottom.setOpaque(false);
        bottom.add(titled("app.monitor.edit.body", null), BorderLayout.NORTH);
        bottom.add(bodyBox, BorderLayout.CENTER);

        // On a low screen the two editors share what there is.
        JPanel editors = new JPanel(new GridBagLayout());
        editors.setOpaque(false);
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.fill = GridBagConstraints.BOTH;
        c.weightx = 1;
        c.weighty = 1;
        c.insets = new Insets(Ui.px(14), 0, 0, 0);
        top.setMinimumSize(Ui.dim(100, 90));
        bottom.setMinimumSize(Ui.dim(100, 90));
        editors.add(top, c);
        editors.add(bottom, c);

        JPanel form = new JPanel(new BorderLayout()) {
            @Override
            public Dimension getPreferredSize() {
                Dimension d = super.getPreferredSize();
                return new Dimension(Ui.px(BODY_WIDTH), Math.min(d.height, maxHeight()));
            }
        };
        form.setOpaque(false);
        form.add(line, BorderLayout.NORTH);
        form.add(editors, BorderLayout.CENTER);
        return form;
    }

    private int maxHeight() {
        if (ctx.frame() == null) return Integer.MAX_VALUE;
        GraphicsConfiguration gc = ctx.frame().getGraphicsConfiguration();
        Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return gc.getBounds().height - in.top - in.bottom - Ui.px(CHROME);
    }

    private JComponent titled(String key, String hintKey) {
        JPanel p = new JPanel(new BorderLayout(Ui.px(10), 0));
        p.setOpaque(false);
        p.add(label(ctx.m(key)), BorderLayout.WEST);
        if (hintKey != null) {
            JLabel hint = new JLabel(ctx.m(hintKey));
            hint.setFont(Ui.font(Font.PLAIN, 12f));
            hint.setForeground(Ui.MUTED);
            p.add(hint, BorderLayout.CENTER);
        }
        return p;
    }

    private void onChange(JTextComponent t) {
        t.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) {
                refresh();
            }

            public void removeUpdate(DocumentEvent e) {
                refresh();
            }

            public void changedUpdate(DocumentEvent e) {
                refresh();
            }
        });
    }

    private EditedRequest edited() {
        Object m = method.getEditor().getItem();
        return from.with(m == null ? "" : m.toString(), url.getText(), headers.getText(), body.getText());
    }

    private void refresh() {
        if (send == null) return; // still being built
        String why = why(edited());
        problem.setText(why == null ? " " : why);
        send.setEnabled(why == null);
    }

    private String why(EditedRequest r) {
        EditedRequest.Problem p = r.problem();
        if (p != null) return ctx.m("app.monitor.edit.error." + p.code(), p.detail());
        String host = r.decryptedHost();
        // The reverse proxy would only answer that it has no route.
        return host != null && !Rewrite.reaches(ctx.rawStore(), host) ? ctx.m("app.monitor.edit.error.reach") : null;
    }

    private void send() {
        EditedRequest r = edited();
        if (why(r) != null) return;
        result = r.toSend();
        dialog.dispose();
    }
}
