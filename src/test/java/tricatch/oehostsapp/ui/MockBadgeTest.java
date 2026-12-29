package tricatch.oehostsapp.ui;

import org.junit.jupiter.api.Test;

import javax.swing.Icon;
import javax.swing.UIManager;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MockBadgeTest {

    @Test
    void theTooltipShowsWhatCameFromOutsideAsText() {
        assertEquals("<html>https://a.test/&lt;b&gt;?x=1&amp;y=2<br>not sent<br>Rewrite: &lt;i&gt;one&lt;/i&gt;, two</html>",
                MonitorTab.mockTip("https://a.test/<b>?x=1&y=2", "not sent", List.of("<i>one</i>", "two")));
    }

    @Test
    void theBadgeStaysWithinTheSizeItTells() {
        Object before = UIManager.get("defaultFont"); // the look and feel's, which is not installed here
        UIManager.put("defaultFont", new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        try {
            checkSize(Ui.badge("Mock"));
        } finally {
            UIManager.put("defaultFont", before);
        }
    }

    private static void checkSize(Icon badge) {
        int w = badge.getIconWidth(), h = badge.getIconHeight();
        BufferedImage image = new BufferedImage(w + 20, h + 20, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        badge.paintIcon(null, g, 10, 10);
        g.dispose();
        int inside = 0;
        for (int x = 0; x < image.getWidth(); x++) {
            for (int y = 0; y < image.getHeight(); y++) {
                if (image.getRGB(x, y) == 0) continue;
                assertTrue(x >= 10 && x < 10 + w && y >= 10 && y < 10 + h, x + "," + y);
                inside++;
            }
        }
        assertTrue(inside > w * h / 2);
    }
}
