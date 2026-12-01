package tricatch.oehostsapp.ui;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;

import static org.junit.jupiter.api.Assertions.*;

/** {@link ImeClickGuard}: releases without a press (the input method ate it) show the banner; a press hides it. */
class ImeClickGuardTest {

    private JLayeredPane pane;
    private ImeClickGuard guard;

    @org.junit.jupiter.api.BeforeAll
    static void lookAndFeel() {
        // The app's look and feel provides the fonts Ui.font derives from (no native library, as in the app).
        System.setProperty("flatlaf.useNativeLibrary", "false");
        com.formdev.flatlaf.FlatLightLaf.setup();
    }

    @BeforeEach
    void setUp() {
        pane = new JLayeredPane();
        pane.setSize(1000, 600);
        guard = new ImeClickGuard(pane, () -> "Clicks are blocked.\nSwitch to <English>.");
    }

    @Test
    void sitsInTheMiddleOfTheWindowAndFollowsItsSize() {
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        assertTrue(guard.banner.isVisible());
        assertEquals(1000, guard.banner.getX() * 2 + guard.banner.getWidth(), 1, "centered across");
        assertEquals(600, guard.banner.getY() * 2 + guard.banner.getHeight(), 1, "centered down");

        pane.setSize(1600, 900);
        guard.place();
        assertEquals(1600, guard.banner.getX() * 2 + guard.banner.getWidth(), 1);
        assertEquals(900, guard.banner.getY() * 2 + guard.banner.getHeight(), 1);
    }

    @Test
    void showsEachLineOfTheMessageEscaped() {
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        String text = guard.banner.getText();
        assertTrue(text.contains("Clicks are blocked.<br>Switch to &lt;English&gt;."), text);
    }

    private void send(int id, int button) {
        int mods = id == MouseEvent.MOUSE_PRESSED
                ? (button == MouseEvent.BUTTON1 ? InputEvent.BUTTON1_DOWN_MASK : InputEvent.BUTTON3_DOWN_MASK) : 0;
        guard.eventDispatched(new MouseEvent(pane, id, System.currentTimeMillis(), mods, 10, 10, 1, false, button));
    }

    private void click(int button) {
        send(MouseEvent.MOUSE_PRESSED, button);
        send(MouseEvent.MOUSE_RELEASED, button);
    }

    @Test
    void normalClicksNeverShowIt() {
        for (int i = 0; i < 5; i++) click(MouseEvent.BUTTON1);
        click(MouseEvent.BUTTON3);
        assertFalse(guard.banner.isVisible());
    }

    @Test
    void oneOrphanReleaseIsAllowed() {
        // Pressed outside the window, released inside.
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        assertFalse(guard.banner.isVisible());
        click(MouseEvent.BUTTON1);
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        assertFalse(guard.banner.isVisible(), "a real press in between starts the count again");
    }

    @Test
    void twoOrphanReleasesShowItAndAPressHidesIt() {
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        send(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1);
        assertTrue(guard.banner.isVisible());
        assertSame(pane, guard.banner.getParent());
        assertEquals(JLayeredPane.POPUP_LAYER, JLayeredPane.getLayer(guard.banner));
        assertTrue(guard.banner.getWidth() > 0 && guard.banner.getX() >= 0, "placed inside the pane");
        // Never takes the mouse from what is under it.
        assertEquals(0, guard.banner.getMouseListeners().length);
        assertNull(guard.banner.getToolTipText());

        // The user switched to English: the next press comes through.
        click(MouseEvent.BUTTON1);
        assertFalse(guard.banner.isVisible());
    }
}
