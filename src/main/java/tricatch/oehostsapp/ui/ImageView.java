package tricatch.oehostsapp.ui;

import javax.swing.JPanel;
import java.awt.Color;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

/** A picture at its own size, or shrunk to fit; a checkerboard shows through where it is transparent. */
final class ImageView extends JPanel {

    private transient BufferedImage image;
    /** {@link #image} halved until it is less than twice the painted size: one big step drops pixels. */
    private transient BufferedImage reduced;

    ImageView() {
        setBackground(Color.WHITE);
    }

    void setImage(BufferedImage image) {
        this.image = image;
        reduced = image;
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        if (image == null || getWidth() <= 0 || getHeight() <= 0) return;
        double scale = Math.min(1, Math.min((double) getWidth() / image.getWidth(), (double) getHeight() / image.getHeight()));
        int w = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(image.getHeight() * scale));
        int x = (getWidth() - w) / 2;
        int y = (getHeight() - h) / 2;
        Graphics2D g2 = (Graphics2D) g.create();
        if (image.getColorModel().hasAlpha()) checkerboard(g2, x, y, w, h);
        // Device pixels: a display scaled to 150% has more of them than w and h say.
        double device = g2.getTransform().getScaleX();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(reducedFor((int) Math.ceil(w * device), (int) Math.ceil(h * device)), x, y, w, h, null);
        g2.dispose();
    }

    private BufferedImage reducedFor(int w, int h) {
        if (reduced.getWidth() < w || reduced.getHeight() < h) reduced = image; // the panel grew
        while (reduced.getWidth() / 2 >= w && reduced.getHeight() / 2 >= h) {
            BufferedImage half = new BufferedImage(reduced.getWidth() / 2, reduced.getHeight() / 2, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = half.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(reduced, 0, 0, half.getWidth(), half.getHeight(), null);
            g.dispose();
            reduced = half;
        }
        return reduced;
    }

    private static void checkerboard(Graphics2D g, int x, int y, int w, int h) {
        Graphics2D c = (Graphics2D) g.create();
        c.clipRect(x, y, w, h);
        int s = Ui.px(8);
        c.setColor(new Color(0xe9ecef));
        for (int row = 0; row * s < h; row++) {
            for (int col = row % 2; col * s < w; col += 2) c.fillRect(x + col * s, y + row * s, s, s);
        }
        c.dispose();
    }
}
