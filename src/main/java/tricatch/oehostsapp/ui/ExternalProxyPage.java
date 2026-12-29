package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.proxy.ExternalProxy;
import tricatch.oehostsapp.proxy.ForwardProxy;
import tricatch.oehostsapp.proxy.HostList;

import javax.swing.*;
import java.awt.*;
import java.util.List;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/**
 * Settings → General → external proxy: the switch, the address and the exceptions of the proxy both
 * of the app's proxies connect through ({@link ExternalProxy}) on the left, put in force by Apply
 * (a change closes the proxy service's connections); what is in force and what is connected to
 * directly on the right.
 */
final class ExternalProxyPage {

    private final SettingsTab tab;
    private final AppContext ctx;
    private final JTextField[] state = new JTextField[2];

    ExternalProxyPage(SettingsTab tab) {
        this.tab = tab;
        this.ctx = tab.ctx();
    }

    JComponent build() {
        Switch on = new Switch(ctx.settings(s -> s.externalProxy.enabled), Ui.BC500);
        JTextField server = Ui.formField(new JTextField(ctx.settings(s -> s.externalProxy.server)), "");
        CodeEditor bypass = new CodeEditor(null);
        bypass.lineHighlighting(HostList::valid);
        bypass.setText(ctx.settings(s -> s.externalProxy.bypass));
        JComponent bypassBox = framed(bypass.scroll);
        bypassBox.setPreferredSize(Ui.dim(100, 150));

        JLabel onLabel = label(ctx.m("app.settings.external.enabled"));
        JLabel serverLabel = label(ctx.m("app.settings.external.server"));
        sameWidth(onLabel, serverLabel);
        JComponent serverNote = desc(ctx.m("app.settings.external.server.desc"));
        JLabel st = tab.status("external");

        JButton[] self = {null};
        JButton apply = self[0] = primary(ctx.m("app.settings.external.apply"), "check", () -> {
            boolean enable = on.isOn();
            String address = server.getText().strip();
            String exceptions = bypass.getText();
            if (enable || !address.isEmpty()) {
                ExternalProxy.Problem p = ExternalProxy.problem(address, ctx.settings(s -> s.fwdproxy.port));
                if (p != null) {
                    error(st, ctx.m(p == ExternalProxy.Problem.SELF
                            ? "app.settings.external.error.self" : "app.settings.external.error.server"));
                    server.requestFocusInWindow();
                    return;
                }
            }
            List<Integer> bad = HostList.problems(exceptions);
            if (!bad.isEmpty()) {
                bypass.goTo(bad.get(0) - 1, 0);
                error(st, ctx.m("app.ssl.invalid", bad.get(0)));
                return;
            }
            int servicePort = ctx.settings(s -> s.fwdproxy.port);
            self[0].setEnabled(false);
            if (st.getClientProperty("flash") instanceof Timer t) t.stop();
            st.setForeground(Ui.MUTED);
            st.setText(ctx.m("app.ssl.applying"));
            Thread.ofVirtual().name("external-proxy-apply").start(() -> {
                String failed = null;
                boolean saved = false;
                try {
                    if (ExternalProxy.leadsHere(address, servicePort)) {
                        failed = "app.settings.external.error.self";
                        return;
                    }
                    ExternalProxy.Config before = ExternalProxy.effective();
                    boolean[] stored = {false};
                    SwingUtilities.invokeAndWait(() -> stored[0] = ctx.saveSettings(s -> {
                        s.externalProxy.enabled = enable;
                        s.externalProxy.server = address;
                        s.externalProxy.bypass = exceptions;
                    }));
                    saved = stored[0];
                    if (!saved) return;
                    ExternalProxy.apply(before);
                    if (ForwardProxy.state() == ForwardProxy.State.FAILED) failed = "app.ssl.apply.failed";
                } catch (InterruptedException | java.lang.reflect.InvocationTargetException e) {
                    throw new IllegalStateException(e);
                } finally {
                    String error = failed;
                    boolean done = saved;
                    SwingUtilities.invokeLater(() -> {
                        self[0].setEnabled(true);
                        refresh();
                        if (error != null) error(st, ctx.m(error));
                        else if (done) ok(st, ctx.m("app.ssl.applied"));
                        else st.setText(" "); // saveSettings said why
                    });
                }
            });
        });

        JPanel table = table(new String[][]{
                {ctx.m("app.settings.server.state"), "-"},
                {ctx.m("app.settings.external.server"), "-"}}, state);
        // A word in the UI language: the mono font's Hangul fallback is taller and gets cut off.
        state[0].setFont(Ui.font(Font.BOLD, 12.5f));
        ctx.listen(ForwardProxy::onChange, this::refresh);
        refresh();

        return fullPage(halves(
                column(desc(ctx.m("app.settings.external.desc")), line(),
                        OeDialog.stack(10, formRow(onLabel, buttons(on)), formRow(serverLabel, server),
                                underField(serverNote, serverLabel)),
                        label(ctx.m("app.settings.external.bypass")), bypassBox,
                        desc(ctx.m("app.settings.external.bypass.syntax")),
                        line(), rightAligned(apply)),
                column(heading(ctx.m("app.settings.server.status.title")), line(), table,
                        (JComponent) Box.createVerticalStrut(Ui.px(18)),
                        heading(ctx.m("app.settings.external.direct.title")), line(),
                        desc(ctx.m("app.settings.external.direct.desc")),
                        (JComponent) Box.createVerticalStrut(Ui.px(18)),
                        heading(ctx.m("app.settings.external.limits.title")), line(),
                        desc(ctx.m("app.settings.external.limits.desc")))));
    }

    private void refresh() {
        var proxy = ExternalProxy.effective().proxy();
        state[0].setText(ctx.m(proxy != null ? "app.ssl.state.on" : "app.ssl.state.off"));
        state[0].setForeground(proxy != null ? Ui.BC700 : Ui.MUTED);
        state[1].setText(proxy == null ? "-" : ExternalProxy.describe(proxy));
    }
}
