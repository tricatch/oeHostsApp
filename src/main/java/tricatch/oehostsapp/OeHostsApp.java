package tricatch.oehostsapp;

import tricatch.oehostsapp.hosts.HostsAgent;
import tricatch.oehostsapp.mcp.McpCli;
import tricatch.oehostsapp.mcp.McpServer;
import tricatch.oehostsapp.proxy.ForwardProxy;
import tricatch.oehostsapp.proxy.ProxyRuntime;
import tricatch.oehostsapp.store.Store;
import tricatch.oehostsapp.ui.MainWindow;
import tricatch.oehostsapp.ui.Ui;
import tricatch.oehostsapp.update.Update;

import com.formdev.flatlaf.FlatLaf;
import com.formdev.flatlaf.FlatLightLaf;

import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * oeHostsApp desktop app: oeHosts / oeProxy / Network as tabs of one Swing window, no browser or
 * local web server needed. Run: {@code java -jar oehostsapp.jar [--data DIR]}. With a command
 * ({@code java -jar oehostsapp.jar [--data DIR] COMMAND [OPTIONS]}) it is the command line of the
 * running app instead ({@link McpCli}) and opens no window.
 */
public final class OeHostsApp {

    /** Held for the life of the process; dropping it would let the lock go. */
    private static SingleInstance instance;

    private OeHostsApp() {}

    public static String version() {
        String v = BuildInfo.version();
        if (v == null) v = OeHostsApp.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    public static void main(String[] args) throws Exception {
        configureLogging();
        // macOS menu bar name instead of the main class; read when AWT starts, so set it first.
        System.setProperty("apple.awt.application.name", "oeHostsApp");
        Path dataDir = AppData.defaultDir();
        List<String> command = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (!command.isEmpty()) {
                // Everything after the command is the command's own.
                command.add(args[i]);
            } else if ("--data".equals(args[i]) && i + 1 < args.length) {
                // Absolute, also in the arguments a restart (macOS respawn, self-update) passes on:
                // it may run in another folder.
                dataDir = Path.of(args[++i]).toAbsolutePath();
                args[i] = dataDir.toString();
            } else if (!args[i].startsWith("-") || "--help".equals(args[i]) || "-h".equals(args[i])) {
                command.add(args[i]);
            } else {
                System.err.println("usage: java -jar oehostsapp.jar [--data DIR] [COMMAND [OPTIONS]]");
                System.exit(2);
            }
        }
        if (!command.isEmpty()) {
            // The command line (McpCli): before the single-instance lock and any window, so it runs
            // next to the app; UTF-8 whatever the console's code page, as AI tools read it.
            PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
            PrintStream err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
            System.exit(McpCli.run(dataDir, command, out, err));
        }
        // The window's path from here on: before the single-instance lock and before AWT starts.
        respawnForMenuBar(args);
        org.slf4j.LoggerFactory.getLogger(OeHostsApp.class).info("oeHostsApp {} on Java {} ({} {}), data {}", version(),
                System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"),
                dataDir.toAbsolutePath());
        instance = SingleInstance.acquire(dataDir);
        if (instance == null) {
            // Another oeHostsApp owns this data directory; it has been asked to show its window.
            System.out.println("[oehostsapp] already running for " + dataDir.toAbsolutePath() + "; showing that window");
            System.exit(0);
        }
        quietClipboardFlavors();
        // Pure-Java rendering: no native FlatLaf DLL to extract (Smart App Control blocks unsigned ones).
        System.setProperty("flatlaf.useNativeLibrary", "false");
        FlatLaf.setGlobalExtraDefaults(Map.of("@accentColor", "#7ab84a"));
        FlatLightLaf.setup();
        UIManager.put("Component.arc", 6);
        UIManager.put("Button.arc", 6);
        UIManager.put("TextComponent.arc", 6);
        UIManager.put("ScrollBar.thumbArc", 999);
        UIManager.put("ScrollBar.thumbInsets", new java.awt.Insets(2, 2, 2, 2));
        UIManager.put("ScrollBar.width", 10);
        UIManager.put("SplitPaneDivider.style", "plain");
        UIManager.put("SplitPane.dividerSize", 5);
        UIManager.put("ToolTip.background", new java.awt.Color(0x212529));
        UIManager.put("ToolTip.foreground", java.awt.Color.WHITE);
        dockIcon();
        Store store = AppData.open(dataDir);
        HostsAgent.start(dataDir);
        ProxyRuntime.start(dataDir, store);
        Thread.ofVirtual().name("fwdproxy-start").start(() -> ForwardProxy.start(store));
        Thread.ofVirtual().name("mcp-start").start(() -> McpServer.start(store));
        Integer fontSize;
        synchronized (store) {
            fontSize = store.data.settings.fontSize;
        }
        SwingUtilities.invokeLater(() -> {
            // Before any screen is built: every size is scaled when it is created.
            Ui.applyFontSize(fontSize);
            MainWindow.open(store);
        });
        Update.setAppArgs(args);
        Update.cleanUp();
        Update.checkInBackground();
        instance.watchFocusRequests(MainWindow::bringToFront);
    }

    /** Set on the copy {@link #respawnForMenuBar} starts, so it does not start another. */
    private static final String RESPAWNED = "oehostsapp.respawned";

    /**
     * macOS: starts this app again as a new child process and ends this one. The app bundle's
     * executable is a shell script that {@code exec}s the launcher script, which {@code exec}s java:
     * the PID stays the one macOS registered for the bundle, but its "pid version" changes, and the
     * menu bar (MenuBarAgent) then refuses the process's status item ("process has mismatched pid
     * version"), so the tray icon is added without an error and never shown. A freshly created
     * child has no such mismatch. The child gets the same JVM options (-Xdock:name, -Xdock:icon,
     * -D...) and arguments, and inherits stdout/stderr, which the launcher sends to the log file.
     * Not for the command line (its exit code would be lost) nor under a debugger (the child could
     * not open the same debug port). If the child cannot be started, this process just goes on.
     */
    private static void respawnForMenuBar(String[] args) {
        // Not Ui.MAC: loading Ui here would touch AWT classes before the child is started.
        boolean mac = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("mac");
        if (!mac || Boolean.getBoolean(RESPAWNED)) return;
        String exe = ProcessHandle.current().info().command().orElse(null);
        if (exe == null) return;
        List<String> jvm = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments();
        if (jvm.stream().anyMatch(a -> a.startsWith("-agentlib:jdwp") || a.startsWith("-Xrunjdwp"))) return;
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        cmd.addAll(jvm);
        cmd.add("-D" + RESPAWNED + "=true");
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(OeHostsApp.class.getName());
        cmd.addAll(List.of(args));
        try {
            new ProcessBuilder(cmd).inheritIO().start();
        } catch (java.io.IOException | RuntimeException e) {
            System.err.println("[oehostsapp] could not start again for the menu bar icon: " + e.getMessage());
            return;
        }
        System.exit(0);
    }

    /**
     * Console log (stderr) through slf4j-simple, for the app and the embedded proxy. The level is
     * {@code info} unless {@code -Doehostsapp.log=debug} (or trace, warn...) is given. Must run before
     * the first logger is created.
     */
    private static void configureLogging() {
        String p = "org.slf4j.simpleLogger.";
        System.setProperty(p + "defaultLogLevel", System.getProperty("oehostsapp.log", "info"));
        System.setProperty(p + "logFile", "System.err");
        System.setProperty(p + "showDateTime", "true");
        System.setProperty(p + "dateTimeFormat", "HH:mm:ss.SSS");
        System.setProperty(p + "showThreadName", "false");
        System.setProperty(p + "showShortLogName", "true");
    }

    /**
     * The macOS Dock shows the Java icon unless the app sets its own through {@link Taskbar}; the
     * window icons do not reach it. It is drawn large (Dock icons are up to 1024px on Retina) by
     * {@link Ui#appIcon}, the same drawing as packaging/macos/oehostsapp.icns. Windows has no such
     * feature and keeps the window icons.
     */
    private static void dockIcon() {
        if (!Taskbar.isTaskbarSupported() || !Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE)) return;
        BufferedImage img = Ui.appIcon(1024, true);
        try {
            Taskbar.getTaskbar().setIconImage(img);
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // keep the default icon
        }
    }

    /**
     * Drops one JDK console message: the first clipboard read of the process (a paste, for one)
     * makes SystemFlavorMap print, for every Java flavor another program put on the clipboard
     * whose class this JVM lacks (IntelliJ's editor copies, for example),
     * {@code Exception "java.lang.ClassNotFoundException: ..."while constructing DataFlavor for: ...}.
     * The text flavor still pastes; every other line goes through unchanged.
     */
    private static void quietClipboardFlavors() {
        PrintStream err = System.err;
        System.setErr(new PrintStream(err, true, err.charset()) {
            @Override
            public void println(String x) {
                if (x != null && x.startsWith("Exception \"") && x.contains("\"while constructing DataFlavor for: ")) return;
                super.println(x);
            }
        });
    }
}
