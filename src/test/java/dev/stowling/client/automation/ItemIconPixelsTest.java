package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class ItemIconPixelsTest {
    private static final String PNG_PREFIX = "data:image/png;base64,";

    @Test
    void flipsRowsUnpremultipliesAlphaAndPreservesRgbChannels() throws IOException {
        // Bottom-up 2x2 RGBA8 sample:
        // Row 0 (bottom in output -> y = 1):
        //   (0,1): opaque red   (220, 40, 20, 255)
        //   (1,1): premul white (128, 128, 128, 128) -> straight (255, 255, 255, 128)
        // Row 1 (top in output -> y = 0):
        //   (0,0): transparent  (99, 88, 77, 0) -> (0, 0, 0, 0)
        //   (1,0): premul blue  (10, 40, 100, 128) -> straight (20, 80, 199, 128)
        byte[] rgba = new byte[] {
            (byte) 220, (byte) 40, (byte) 20, (byte) 255,
            (byte) 128, (byte) 128, (byte) 128, (byte) 128,
            (byte) 99, (byte) 88, (byte) 77, (byte) 0,
            (byte) 10, (byte) 40, (byte) 100, (byte) 128
        };

        String uri = ItemIconPixels.toPngDataUri(rgba, 2, 2);
        BufferedImage image = decode(uri);

        assertEquals(2, image.getWidth());
        assertEquals(2, image.getHeight());

        // Top-left (0, 0): fully transparent black
        assertEquals(0x00000000, image.getRGB(0, 0));

        // Top-right (1, 0): unpremultiplied semi-transparent blue
        int topRight = image.getRGB(1, 0);
        assertEquals(128, topRight >>> 24);
        assertEquals(20, (topRight >>> 16) & 255);
        assertEquals(80, (topRight >>> 8) & 255);
        assertEquals(199, topRight & 255);

        // Bottom-left (0, 1): opaque red with distinct R/B channels
        int bottomLeft = image.getRGB(0, 1);
        assertEquals(255, bottomLeft >>> 24);
        assertEquals(220, (bottomLeft >>> 16) & 255);
        assertEquals(40, (bottomLeft >>> 8) & 255);
        assertEquals(20, bottomLeft & 255);

        // Bottom-right (1, 1): unpremultiplied translucent white glass pixel
        int bottomRight = image.getRGB(1, 1);
        assertEquals(128, bottomRight >>> 24);
        assertEquals(255, (bottomRight >>> 16) & 255);
        assertEquals(255, (bottomRight >>> 8) & 255);
        assertEquals(255, bottomRight & 255);
    }

    @Test
    void rejectsInvalidPixelBufferDimensions() {
        assertThrows(IllegalArgumentException.class,
                () -> ItemIconPixels.toPngDataUri(new byte[12], 2, 2));
        assertThrows(IllegalArgumentException.class,
                () -> ItemIconPixels.toPngDataUri(new byte[0], 0, 2));
    }

    private static BufferedImage decode(String uri) throws IOException {
        assertTrue(uri.startsWith(PNG_PREFIX));
        byte[] bytes = Base64.getDecoder().decode(uri.substring(PNG_PREFIX.length()));
        return ImageIO.read(new ByteArrayInputStream(bytes));
    }
}
