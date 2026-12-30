package tricatch.oehostsapp.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tricatch.oehostsapp.store.Store;

import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AutosaveTest {

    @TempDir
    Path dir;

    /** What ItemPanel.reloadFromStore keeps an edit by: a refused one is still based on what the store holds. */
    @Test
    void aRefusedEditIsStillBasedOnTheStoredContent() throws Exception {
        AppContext ctx = new AppContext(Store.open(dir.resolve("oehostsapp.json")));
        SwingUtilities.invokeAndWait(() -> {
            System.setProperty("flatlaf.useNativeLibrary", "false");
            com.formdev.flatlaf.FlatLightLaf.setup();
            Autosave a = new Autosave(ctx, new CodeEditor(null), new JLabel(), (id, content) ->
                    content.endsWith(" ") ? Autosave.Result.refused("half a line") : Autosave.Result.OK);
            assertFalse(a.basedOn(""), "nothing is open");
            a.activate("id", "stored");
            a.changed("stored\nhalf ");
            a.flush();
            assertTrue(a.basedOn("stored"));
            assertFalse(a.basedOn("changed by a tool"));

            a.changed("stored\nwhole");
            a.flush();
            assertTrue(a.basedOn("stored\nwhole"));
            assertFalse(a.basedOn("stored"));
            a.activate(null, null);
        });
    }
}
