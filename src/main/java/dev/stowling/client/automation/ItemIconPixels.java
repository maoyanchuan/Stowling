package dev.stowling.client.automation;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;

public final class ItemIconPixels {
    private ItemIconPixels() {}

    /** Encodes bottom-up, premultiplied RGBA8 readback as a straight-alpha PNG. */
    public static String toPngDataUri(byte[] rgba, int width, int height) throws IOException {
        if (width <= 0 || height <= 0
                || rgba.length != Math.multiplyExact(Math.multiplyExact(width, height), 4)) {
            throw new IllegalArgumentException("Expected width × height RGBA8 pixels");
        }
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        int offset = 0;
        for (int y = height - 1; y >= 0; y--) {
            for (int x = 0; x < width; x++) {
                int r = rgba[offset++] & 255;
                int g = rgba[offset++] & 255;
                int b = rgba[offset++] & 255;
                int a = rgba[offset++] & 255;
                if (a == 0) {
                    continue; // A newly allocated ARGB image is transparent black.
                }
                if (a < 255) {
                    r = unpremultiply(r, a);
                    g = unpremultiply(g, a);
                    b = unpremultiply(b, a);
                }
                image.setRGB(x, y, a << 24 | r << 16 | g << 8 | b);
            }
        }
        var png = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", png)) {
            throw new IOException("PNG writer unavailable");
        }
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
    }

    private static int unpremultiply(int channel, int alpha) {
        return Math.min(255, (channel * 255 + alpha / 2) / alpha);
    }
}
