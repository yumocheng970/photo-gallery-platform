package com.photogallery.imagelambda.image;

import static org.assertj.core.api.Assertions.assertThat;

import com.photogallery.imagelambda.support.TestImages;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class JpegHeaderTest {

    @Test
    void cmykFixtureHasFourComponents() {
        assertThat(JpegHeader.componentCount(TestImages.resource("/fixtures/cmyk.jpg"))).hasValue(4);
    }

    @Test
    void rgbJpegHasThreeComponents() {
        assertThat(JpegHeader.componentCount(TestImages.jpeg(16, 16))).hasValue(3);
        // Pillow-written fixture with an EXIF APP1 segment before the frame header.
        assertThat(JpegHeader.componentCount(TestImages.resource("/fixtures/exif/orientation-6.jpg"))).hasValue(3);
    }

    @Test
    void greyscaleJpegHasOneComponent() {
        BufferedImage grey = new BufferedImage(16, 16, BufferedImage.TYPE_BYTE_GRAY);
        assertThat(JpegHeader.componentCount(TestImages.encode(grey, "jpeg"))).hasValue(1);
    }

    @Test
    void nonJpegOrTruncatedHeaderIsEmptyNeverAnException() {
        assertThat(JpegHeader.componentCount(TestImages.png(8, 8))).isEmpty();
        assertThat(JpegHeader.componentCount(new byte[0])).isEmpty();
        byte[] jpeg = TestImages.jpeg(16, 16);
        for (int len = 0; len < 40; len++) {
            JpegHeader.componentCount(Arrays.copyOf(jpeg, len)); // must not throw
        }
    }
}
