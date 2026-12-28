package tricatch.oehostsapp.ui;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ImageBodyTest {

    /** 64 x 40, lossy. */
    private static final String WEBP = "UklGRqQCAABXRUJQVlA4IJgCAADwEgCdASpAACgAPpE8mEgloyKhKrv8+LASCWwAw21BV53+/Jfxy/YD4Nqc/K/tn+wGGZ80H8A/CX5AfkT+jeoj/bt0B+qv9w6zH/m9QD/VdQB6AHlVf6X+6fCL+qf7Ae07ml/Xv/XTnspkLfAA5OsxBsXp55GhFZBRZuvypY8qxol7NUM4aMkHqGyN5KgtVabdIJefGXB/qlmVMn8dGoeAAP7uSejINrQQ7718Iq2bQC7AfRpjjvYbWOZcLsX3jrAyhGHaY1jfxh8ZR9Uzr+Jh42/jx9RXS6+RY64rEKQf0Y///BQWP+WCg/f6Q4pin+uZf/4AV2Hf+VpvPWLJnJRENQa7tz9Cfr6XuvUU7/vRWJCMacks0+2NG3mCGQg6+vP/uaP8tK0cHVv5MX/0WaWSn4L5pRfk28K3Zx3TYFtt9RWmp9yGbLhUQZUDEsOnyUjYURql2G8v8lHX7TLlza1bcGlc08xuTcijJUj7lOX8GLUb/N8oI+tMAQQ04fKPtNWR9O+XWGTU2UlY+X6sUGYTqA0RbHhpHmyqEYMurkFKc6i32YUWbHg81/61lkJB3ERRKphpLQxKQ7SIklHENZEyTqLRx/88PmV3PZ9zq5uzGlkXE20ysliVRsURZzyug/5M5m9dXEXvGvtLigflXe5fLbgxvQcXADB3pzi5faTi4YdvvzqrCn5dCOd6Nu6/9vMvq52I2Y8f/SQd/69KiO/X0UeG1vttIERNGUDuUN5X4CEVfORYWrxMNDs2bfqy7cJ/G74xW8yHkLcHEWzPKVzHWhH0CejO7CEsqnewWsPxczxA2BHDMkrH3QElUO+rEF7AfgihaBYl8CtsqPK2tpA1S7gECFt+5hD69TNo53/JBZ+lzAiYAAAA";

    private static List<String> type(String t) {
        return List.of("HTTP/1.1 200 OK", "Content-Type: " + t);
    }

    private static byte[] encoded(String format) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB), format, out));
        return out.toByteArray();
    }

    @Test
    void readsTheUsualFormats() throws Exception {
        for (String f : List.of("png", "jpeg", "gif", "bmp")) {
            ImageBody i = ImageBody.read(encoded(f), type("image/" + f));
            assertNotNull(i, f);
            assertEquals(20, i.image().getWidth(), f);
            assertFalse(i.animated(), f);
        }
        ImageBody webp = ImageBody.read(Base64.getDecoder().decode(WEBP), type("image/webp"));
        assertEquals("WEBP", webp.format());
        assertEquals(64, webp.image().getWidth());
        assertEquals(40, webp.image().getHeight());
    }

    @Test
    void readsAnIcon() throws Exception {
        byte[] png = encoded("png");
        ByteBuffer ico = ByteBuffer.allocate(22 + png.length).order(ByteOrder.LITTLE_ENDIAN);
        ico.putShort((short) 0).putShort((short) 1).putShort((short) 1);
        ico.put((byte) 20).put((byte) 10).put((byte) 0).put((byte) 0).putShort((short) 1).putShort((short) 32).putInt(png.length).putInt(22).put(png);
        ImageBody i = ImageBody.read(ico.array(), type("image/x-icon"));
        assertEquals("ICO", i.format());
        assertEquals(20, i.image().getWidth());
    }

    @Test
    void aDamagedOrHugePictureIsNotShown() throws Exception {
        byte[] png = encoded("png");
        assertNull(ImageBody.read("not an image".getBytes(), type("image/png")));
        ByteBuffer.wrap(png).putInt(16, 100_000).putInt(20, 100_000);
        assertNull(ImageBody.read(png, type("image/png")));
    }

    @Test
    void whatCountsAsAPicture() throws Exception {
        assertTrue(ImageBody.likely(new byte[]{1}, type("image/avif")));
        assertFalse(ImageBody.likely("<svg/>".getBytes(), type("image/svg+xml")));
        assertTrue(ImageBody.likely(encoded("png"), type("application/octet-stream")));
        assertFalse(ImageBody.likely(encoded("png"), type("text/plain")));
        assertFalse(ImageBody.likely(null, type("image/png")));
    }
}
