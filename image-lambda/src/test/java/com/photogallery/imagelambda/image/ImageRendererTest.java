package com.photogallery.imagelambda.image;

import static org.assertj.core.api.Assertions.assertThat;

import com.photogallery.imagelambda.support.TestImages;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ImageRendererTest {

    private final ImageRenderer renderer = new ImageRenderer(Watermark.fromClasspath());

    @ParameterizedTest(name = "{0}x{1} max {2} -> {3}x{4}")
    @CsvSource({
            "3000, 2000, 2048, 2048, 1365",   // landscape
            "3000, 2000,  400,  400,  267",
            "2000, 3000, 2048, 1365, 2048",   // portrait
            "2000, 3000,  400,  267,  400",
            "1000, 1000,  400,  400,  400",   // square
            " 300,  200, 2048,  300,  200",   // smaller than target: never upscaled
            " 300,  200,  400,  300,  200",
            "5000,    3,  400,  400,    1"    // extreme panorama: height never rounds to 0
    })
    void resizesWithinMaxSideKeepingAspectRatioWithoutUpscaling(int w, int h, int max, int ew, int eh) throws IOException {
        RenderedJpeg out = renderer.render(TestImages.gradient(w, h), max);
        assertThat(out.width()).isEqualTo(ew);
        assertThat(out.height()).isEqualTo(eh);

        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(out.bytes()));
        assertThat(decoded.getWidth()).isEqualTo(ew);
        assertThat(decoded.getHeight()).isEqualTo(eh);
    }

    @Test
    void outputIsJpegWithNoExifSegment() {
        byte[] jpeg = renderer.render(TestImages.gradient(800, 600), 400).bytes();
        assertThat(jpeg[0] & 0xFF).isEqualTo(0xFF);
        assertThat(jpeg[1] & 0xFF).isEqualTo(0xD8);
        // Original EXIF (GPS, camera serial) is never copied into client-visible images.
        assertThat(ExifOrientation.fromJpeg(jpeg)).isEqualTo(1);
        assertThat(containsApp1Exif(jpeg)).isFalse();
    }

    @Test
    void watermarkVisiblyChangesTheCentreButNotTheCorners() throws IOException {
        BufferedImage plain = TestImages.solid(1200, 800, new Color(40, 90, 160));
        BufferedImage marked = ImageIO.read(new ByteArrayInputStream(renderer.render(plain, 2048).bytes()));
        BufferedImage unmarked = ImageIO.read(new ByteArrayInputStream(ImageRenderer.encodeJpeg(plain)));

        // Centre band, where the watermark sits: noticeably different (white text + dark outline at 45%).
        double centreDiff = meanAbsDiff(marked, unmarked, 300, 380, 600, 40);
        // Corner: no watermark, only JPEG noise.
        double cornerDiff = meanAbsDiff(marked, unmarked, 10, 10, 100, 100);

        assertThat(centreDiff).isGreaterThan(15.0);
        assertThat(cornerDiff).isLessThan(3.0);
    }

    @Test
    void previewIsWatermarkedToo() throws IOException {
        BufferedImage plain = TestImages.solid(1200, 800, new Color(40, 90, 160));
        BufferedImage marked = ImageIO.read(new ByteArrayInputStream(renderer.render(plain, 400).bytes()));
        double[] centre = TestImages.meanRgb(marked, 100, 126, 200, 14);
        double[] corner = TestImages.meanRgb(marked, 5, 5, 30, 30);
        assertThat(Math.abs(centre[0] - corner[0]) + Math.abs(centre[1] - corner[1]) + Math.abs(centre[2] - corner[2]))
                .isGreaterThan(30.0);
    }

    @Test
    void renderingDoesNotModifyTheSharedSource() {
        BufferedImage src = TestImages.solid(300, 200, Color.GRAY);
        int before = src.getRGB(150, 100);
        renderer.render(src, 400); // same size: the watermark must go on a copy
        renderer.render(src, 100);
        assertThat(src.getRGB(150, 100)).isEqualTo(before);
    }

    /** Mean absolute per-channel difference over a rectangle (0 = identical, 255 = opposite). */
    private static double meanAbsDiff(BufferedImage a, BufferedImage b, int x0, int y0, int w, int h) {
        double sum = 0;
        for (int y = y0; y < y0 + h; y++) {
            for (int x = x0; x < x0 + w; x++) {
                int pa = a.getRGB(x, y);
                int pb = b.getRGB(x, y);
                sum += Math.abs(((pa >> 16) & 0xFF) - ((pb >> 16) & 0xFF))
                        + Math.abs(((pa >> 8) & 0xFF) - ((pb >> 8) & 0xFF))
                        + Math.abs((pa & 0xFF) - (pb & 0xFF));
            }
        }
        return sum / (w * h * 3.0);
    }

    private static boolean containsApp1Exif(byte[] b) {
        for (int i = 0; i + 9 < b.length; i++) {
            if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xE1
                    && b[i + 4] == 'E' && b[i + 5] == 'x' && b[i + 6] == 'i' && b[i + 7] == 'f') {
                return true;
            }
        }
        return false;
    }
}
