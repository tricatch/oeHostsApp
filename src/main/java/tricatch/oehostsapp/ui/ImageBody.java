package tricatch.oehostsapp.ui;

import com.twelvemonkeys.imageio.plugins.bmp.ICOImageReaderSpi;
import com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi;
import tricatch.oehostsapp.proxy.ProxyMonitor;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.spi.ImageReaderSpi;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** A picture in a body: PNG, JPEG, GIF, BMP and TIFF by the JDK, WebP and ICO by TwelveMonkeys. */
record ImageBody(BufferedImage image, String format, boolean animated) {

    /** Decoded, a pixel takes 4 bytes whatever the file's size: a small file can claim a huge picture. */
    static final long MAX_PIXELS = 25_000_000;

    /** Used directly: two jars with the same META-INF/services file do not both survive in the merged jar. */
    private static final List<ImageReaderSpi> EXTRA = List.of(new WebPImageReaderSpi(), new ICOImageReaderSpi());

    /** Whether the body is worth decoding: declared an image, or undeclared with an image's first bytes. SVG is text. */
    static boolean likely(byte[] body, List<String> headers) {
        if (body == null || body.length == 0) return false;
        String type = ProxyMonitor.header(headers, "Content-Type");
        type = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        if (type.startsWith("image/")) return !type.startsWith("image/svg");
        if (!type.isEmpty() && !type.startsWith("application/octet-stream") && !type.startsWith("binary/")) return false;
        return starts(body, 0, 0x89, 'P', 'N', 'G') || starts(body, 0, 0xFF, 0xD8, 0xFF) || starts(body, 0, 'G', 'I', 'F', '8')
                || starts(body, 0, 'R', 'I', 'F', 'F') && starts(body, 8, 'W', 'E', 'B', 'P');
    }

    private static boolean starts(byte[] b, int at, int... magic) {
        if (b.length < at + magic.length) return false;
        for (int i = 0; i < magic.length; i++) if ((b[at + i] & 0xFF) != magic[i]) return false;
        return true;
    }

    /** The decoded picture (an animation's first frame, an icon's largest size), or null when it cannot be shown. */
    static ImageBody read(byte[] body, List<String> headers) {
        byte[] data = ProxyMonitor.decoded(body, headers);
        if (data == null) return null;
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            ImageReader reader = reader(in);
            if (reader == null) return null;
            try {
                reader.setInput(in);
                String format = reader.getFormatName().toUpperCase(Locale.ROOT);
                int count = reader.getNumImages(true);
                int best = 0;
                if ("ICO".equals(format)) {
                    for (int i = 1; i < count; i++) if (reader.getWidth(i) > reader.getWidth(best)) best = i;
                }
                if ((long) reader.getWidth(best) * reader.getHeight(best) > MAX_PIXELS) return null;
                return new ImageBody(reader.read(best), format, count > 1 && ("GIF".equals(format) || "WEBP".equals(format)));
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) { // damaged files make readers throw either
            return null;
        }
    }

    private static ImageReader reader(ImageInputStream in) throws IOException {
        for (ImageReaderSpi spi : EXTRA) if (spi.canDecodeInput(in)) return spi.createReaderInstance();
        Iterator<ImageReader> found = ImageIO.getImageReaders(in);
        return found.hasNext() ? found.next() : null;
    }
}
