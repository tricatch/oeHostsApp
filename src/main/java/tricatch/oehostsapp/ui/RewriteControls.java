package tricatch.oehostsapp.ui;

import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;
import tricatch.oehostsapp.proxy.Rewrite;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Rewrite in the Network tab's navbar, next to the SSL proxy: one button of two halves,
 * {@code [on/off | rules]}. The left half switches at once, the right opens {@link RewriteDialog}.
 * Both halves show the state together: dim while off, on white while on, amber when a rule cannot
 * apply (the stored text has problems, or a switched-on rule's domain does not pass oe-proxy).
 *
 * <p>Every settings change puts the stored rules in force again ({@link Rewrite#apply}), so the
 * switch, every change in the dialog and a backup restore all take effect the same way.
 */
final class RewriteControls {

    /** Amber: the Network table's color for 4xx, as the SSL proxy's warning. */

    private final AppContext ctx;
    private final Consumer<String> addSslDomain;
    final JPanel panel;
    private final JButton toggle;
    private final JButton settings;

    /** @param addSslDomain adds a domain to the SSL proxy and turns it on (the SSL controls' own) */
    RewriteControls(AppContext ctx, Consumer<String> addSslDomain) {
        this.ctx = ctx;
        this.addSslDomain = addSslDomain;
        toggle = Ui.navPairButton(null, this::toggle);
        settings = Ui.navPairButton(ctx.m("app.rewrite.settings"), this::open);
        panel = Ui.navPair(toggle, settings);
        ctx.onSettingsChanged(() -> {
            Rewrite.apply(ctx.rawStore());
            refresh();
        });
        refresh();
    }

    /** Opens the rules. */
    void open() {
        RewriteDialog.show(ctx, addSslDomain);
        refresh();
    }

    /** Adds a rule made from a request ({@link RewriteWizard}) to the stored rules and puts it in force. */
    void add(String rule) {
        String why = RewriteDialog.save(ctx, Rewrite.withRule(ctx.settings(st -> st.rewrite.rules), rule));
        ctx.toast(why != null ? why : RewriteDialog.addedMessage(ctx));
    }

    private void toggle() {
        boolean on = !ctx.settings(st -> st.rewrite.enabled);
        if (!ctx.saveSettings(st -> st.rewrite.enabled = on)) return;
        ctx.fireSettingsChanged();
        if (!on) {
            ctx.toast(ctx.m("app.rewrite.turned.off"));
        } else if (Rewrite.parseOrNone(ctx.settings(st -> st.rewrite.rules)).isEmpty()) {
            open(); // switched on with nothing to apply: ask for the rules
        } else {
            List<String> problems = problems(ctx);
            ctx.toast(problems.isEmpty() ? ctx.m("app.rewrite.turned.on") : problems.get(0));
        }
    }

    /** Shows the stored state; also called when the Network tab is shown. */
    void refresh() {
        boolean on = ctx.settings(st -> st.rewrite.enabled);
        List<String> problems = on ? problems(ctx) : List.of();
        // Green whenever on, like every switch of the Network tab; problems are in the tooltip.
        Color color = on ? Ui.BC700 : Ui.NAV_ICON;
        Color hover = on ? color : Ui.NAV_ICON_HOVER;
        // On: a pencil with sparkles; off: a struck-out pencil. The settings half is the pencil with a cog.
        showIcon(toggle, on ? "pencil-sparkles" : "pencil-off", color, hover);
        showIcon(settings, "pencil-cog", color, hover);
        panel.putClientProperty(Ui.NAV_ON, on);
        String tip = ctx.m(on ? "app.rewrite.toggle.on" : "app.rewrite.toggle.off");
        // Our own messages only (rule names are not shown here), escaped all the same.
        toggle.setToolTipText(problems.isEmpty() ? tip
                : "<html>" + Ui.esc(tip) + "<br>" + String.join("<br>", problems.stream().map(Ui::esc).toList()) + "</html>");
        panel.repaint();
    }

    private static void showIcon(JButton b, String icon, Color color, Color hover) {
        b.setIcon(Ui.icon(icon, 15, color));
        b.setRolloverIcon(Ui.icon(icon, 15, hover));
        b.setDisabledIcon(Ui.icon(icon, 15, Ui.NAV_ICON_DISABLED));
    }

    /** What keeps the stored rules, while Rewrite is on, from applying; the most important first. */
    static List<String> problems(AppContext ctx) {
        String text = ctx.settings(st -> st.rewrite.rules);
        List<String> out = new ArrayList<>();
        if (!RewriteRules.problems(text).isEmpty()) {
            out.add(ctx.m("app.rewrite.warn.problems"));
            return out;
        }
        RewriteRules rules = Rewrite.parseOrNone(text);
        if (rules.isEmpty()) out.add(ctx.m("app.rewrite.warn.none"));
        List<RewriteRule> unreached = Rewrite.unreached(ctx.rawStore(), rules);
        if (!unreached.isEmpty()) out.add(ctx.m("app.rewrite.warn.unreached", unreached.size()));
        return out;
    }
}
