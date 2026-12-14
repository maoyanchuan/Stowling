package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.imageio.ImageIO;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.Resource;
import org.junit.jupiter.api.Test;

class MinecraftBackpackIconTest {
    @Test
    void projectsInheritedGlassSpriteAndShadesOnlyItsColor() throws IOException {
        var files = Map.of(
                "minecraft:items/white_stained_glass.json", """
                        {"model":{"type":"minecraft:model","model":"minecraft:block/white_stained_glass"}}
                        """.getBytes(StandardCharsets.UTF_8),
                "minecraft:models/block/white_stained_glass.json", """
                        {"parent":"minecraft:block/test_cube","textures":{"glass":{
                          "force_translucent":true,"sprite":"minecraft:block/test_pane"}}}
                        """.getBytes(StandardCharsets.UTF_8),
                "minecraft:models/block/test_cube.json", """
                        {"textures":{"all":"#glass"}}
                        """.getBytes(StandardCharsets.UTF_8),
                "minecraft:textures/block/test_pane.png", glassTexture());
        String result;
        try (var resources = new MultiPackResourceManager(PackType.CLIENT_RESOURCES, List.of()) {
            @Override
            public Optional<Resource> getResource(Identifier path) {
                return Optional.ofNullable(files.get(path.toString()))
                        .map(bytes -> new Resource(null, () -> new ByteArrayInputStream(bytes)));
            }
        }) {
            result = MinecraftBackpackIcon.read(resources, "minecraft:white_stained_glass");
        }
        String prefix = "data:image/png;base64,";
        assertTrue(result.startsWith(prefix));
        byte[] png = Base64.getDecoder().decode(result.substring(prefix.length()));
        BufferedImage icon = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(icon);
        for (int x : new int[]{0, icon.getWidth() - 1}) {
            for (int y : new int[]{0, icon.getHeight() - 1}) {
                assertEquals(0, icon.getRGB(x, y) >>> 24);
            }
        }
        // Sample inside each face, away from shared edges.
        Color left = new Color(icon.getRGB(12, 20), true);
        Color right = new Color(icon.getRGB(25, 18), true);
        assertEquals(left.getRGB(), icon.getRGB(18, 10));
        assertEquals(128, left.getAlpha());
        assertEquals(128, right.getAlpha());
        assertTrue(right.getRed() < left.getRed());
        assertTrue(right.getGreen() < left.getGreen());
        assertTrue(right.getBlue() < left.getBlue());
        assertEquals(0, icon.getRGB(19, 21) >>> 24, "Clear texel inside the shaded face");
    }

    private static byte[] glassTexture() throws IOException {
        BufferedImage texture = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        texture.setRGB(1, 0, 0x80E0D0C0);
        texture.setRGB(1, 1, 0x80E0D0C0);
        var png = new ByteArrayOutputStream();
        ImageIO.write(texture, "png", png);
        return png.toByteArray();
    }
}
