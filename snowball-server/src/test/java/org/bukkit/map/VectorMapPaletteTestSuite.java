package org.bukkit.map;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("removal")
class VectorMapPaletteTestSuite {
    @Test
    void imageConversionMatchesPaperIncludingTransparencyAndScalarTail() {
        Random random = new Random(197);
        for (int count : new int[] {1, 63, 64, 67, 4099}) {
            BufferedImage image = new BufferedImage(count, 1, BufferedImage.TYPE_INT_ARGB);
            for (int i = 0; i < count; ++i) {
                int alpha = switch (i % 5) { case 0 -> 0; case 1 -> 127; case 2 -> 128; default -> 255; };
                image.setRGB(i, 0, alpha << 24 | random.nextInt(1 << 24));
            }
            BufferedImage copy = new BufferedImage(count, 1, BufferedImage.TYPE_INT_ARGB);
            var graphics = copy.createGraphics();
            graphics.drawImage(image, 0, 0, null);
            graphics.dispose();
            byte[] actual = MapPalette.imageToBytes(image);
            int[] pixels = copy.getRGB(0, 0, count, 1, null, 0, count);
            for (int i = 0; i < count; ++i) assertEquals(MapPalette.matchColor(new Color(pixels[i], true)), actual[i]);
            if (count >= 64 && ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent()) {
                byte[] direct = new byte[count];
                int end = VectorMapPalette.convert(pixels, direct);
                assertTrue(end > 0);
                for (int i = 0; i < end; ++i) assertEquals(actual[i], direct[i]);
            }
        }
    }
}
