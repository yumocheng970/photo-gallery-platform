package com.photogallery.imagelambda.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.imagelambda.RejectedException;
import com.photogallery.imagelambda.RejectionReason;
import com.photogallery.imagelambda.support.TestImages;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.Arrays;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ImageDecoderTest {

    private final ImageDecoder decoder = new ImageDecoder(ImageLimits.DEFAULTS);

    // ---------- EXIF orientation, with real JPEG fixtures ----------

    /**
     * Expected results come from fixtures/exif/manifest.json, computed by Pillow's ImageOps.exif_transpose
     * (an independent implementation), not hand-written here.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    void appliesExifOrientationLikeAnIndependentImplementation(int orientation) throws Exception {
        String name = "orientation-" + orientation + ".jpg";
        JsonNode expected = manifest().get(name);

        DecodedImage decoded = decoder.decode(TestImages.resource("/fixtures/exif/" + name));

        assertThat(decoded.orientation()).isEqualTo(orientation);
        assertThat(decoded.storedWidth()).isEqualTo(120);
        assertThat(decoded.storedHeight()).isEqualTo(80);
        assertThat(decoded.image().getWidth()).isEqualTo(expected.get("width").asInt());
        assertThat(decoded.image().getHeight()).isEqualTo(expected.get("height").asInt());
        assertThat(redCorner(decoded.image())).isEqualTo(expected.get("redCorner").asText());
    }

    /** The reason ExifOrientation exists: plain ImageIO ignores the tag. If a JDK ever changes this, we want to know. */
    @Test
    void plainImageIoDoesNotApplyExifOrientation() throws Exception {
        BufferedImage raw = ImageIO.read(new ByteArrayInputStream(TestImages.resource("/fixtures/exif/orientation-6.jpg")));
        assertThat(raw.getWidth()).isEqualTo(120);      // not rotated: still the stored 120x80
        assertThat(raw.getHeight()).isEqualTo(80);
        assertThat(redCorner(raw)).isEqualTo("top-left"); // upright image has it top-right
    }

    @Test
    void pngIgnoresOrientation() throws Exception {
        assertThat(decoder.decode(TestImages.png(30, 20)).orientation()).isEqualTo(1);
    }

    // ---------- format detection from bytes ----------

    @Test
    void acceptsJpegAndPngAndReturnsOpaqueRgb() throws Exception {
        DecodedImage jpeg = decoder.decode(TestImages.jpeg(64, 48));
        DecodedImage png = decoder.decode(TestImages.png(64, 48));
        assertThat(jpeg.format()).isEqualTo("jpeg");
        assertThat(png.format()).isEqualTo("png");
        assertThat(jpeg.image().getType()).isEqualTo(BufferedImage.TYPE_INT_RGB);
        assertThat(png.image().getType()).isEqualTo(BufferedImage.TYPE_INT_RGB);
    }

    @Test
    void transparentPngIsFlattenedOntoWhiteNotBlack() throws Exception {
        BufferedImage img = decoder.decode(TestImages.transparentPng(20, 20)).image();
        assertThat(img.getRGB(10, 10) & 0xFFFFFF).isEqualTo(0xFFFFFF);
        assertThat(img.getRGB(10, 0) & 0xFFFFFF).isEqualTo(0x000000); // the opaque row survives
    }

    @Test
    void rejectsGifEvenThoughImageIoCanReadIt() {
        assertRejected(TestImages.gif(10, 10), RejectionReason.UNSUPPORTED_FORMAT);
    }

    @Test
    void rejectsArbitraryBytesWhateverTheyClaimToBe() {
        assertRejected("this is not an image, despite Content-Type: image/jpeg".getBytes(), RejectionReason.UNSUPPORTED_FORMAT);
        assertRejected(new byte[0], RejectionReason.UNSUPPORTED_FORMAT);
    }

    // ---------- corruption ----------

    @Test
    void rejectsTruncatedJpeg() {
        byte[] full = TestImages.jpeg(200, 150);
        assertRejected(Arrays.copyOf(full, full.length / 2), RejectionReason.DECODE_FAILED);
    }

    @Test
    void rejectsTruncatedPng() {
        byte[] full = TestImages.png(200, 150);
        assertRejected(Arrays.copyOf(full, full.length / 2), RejectionReason.DECODE_FAILED);
    }

    @Test
    void rejectsJpegCutInsideTheHeader() {
        assertRejected(Arrays.copyOf(TestImages.jpeg(200, 150), 40), RejectionReason.DECODE_FAILED);
    }

    /**
     * Real Adobe CMYK JPEG written by Pillow. On JDK 21, ImageIO CAN decode it, but the colour conversion is approximate
     * ((255,128,128) vs Pillow's (255,55,55) for the same pixel), so the decoder rejects 4-component JPEGs up front
     * with UNSUPPORTED_COLOR_SPACE instead of publishing wrong colours.
     */
    @Test
    void rejectsCmykJpegAsUnsupportedColorSpace() {
        assertRejected(TestImages.resource("/fixtures/cmyk.jpg"), RejectionReason.UNSUPPORTED_COLOR_SPACE);
    }

    /** Documents WHY we reject: the JDK would otherwise accept it. If this ever fails, revisit the decision. */
    @Test
    void plainImageIoWouldHaveDecodedTheCmykFixture() throws Exception {
        BufferedImage raw = ImageIO.read(new ByteArrayInputStream(TestImages.resource("/fixtures/cmyk.jpg")));
        assertThat(raw).isNotNull();
        assertThat(raw.getRaster().getNumBands()).isEqualTo(4);
    }

    @Test
    void greyscaleJpegIsStillAccepted() throws Exception {
        BufferedImage grey = new BufferedImage(40, 30, BufferedImage.TYPE_BYTE_GRAY);
        DecodedImage decoded = decoder.decode(TestImages.encode(grey, "jpeg"));
        assertThat(decoded.image().getType()).isEqualTo(BufferedImage.TYPE_INT_RGB);
    }

    // ---------- limits enforced from the header, before decoding ----------

    /** 100,000 x 100,000 x 3 bytes = 30 GB if decoded. Must be rejected from IHDR alone, fast, with no OOM. */
    @Test
    void rejectsDecompressionBombFromHeaderAlone() {
        byte[] bomb = TestImages.pngHeaderOnly(100_000, 100_000);
        assertThat(bomb.length).isLessThan(100);
        long start = System.nanoTime();
        assertRejected(bomb, RejectionReason.DIMENSIONS_TOO_LARGE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void rejectsPixelCountOverLimitEvenWhenEachSideIsAllowed() {
        // 9,000 x 9,000 = 81 MP: each side <= 10,000 but over the 40 MP default
        assertRejected(TestImages.pngHeaderOnly(9_000, 9_000), RejectionReason.PIXEL_LIMIT_EXCEEDED);
    }

    @Test
    void limitsAreConfigurable() {
        ImageDecoder strict = new ImageDecoder(new ImageLimits(1024 * 1024, 100, 100, 5_000));
        assertThatThrownBy(() -> strict.decode(TestImages.jpeg(101, 10)))
                .isInstanceOf(RejectedException.class)
                .extracting(e -> ((RejectedException) e).reason()).isEqualTo(RejectionReason.DIMENSIONS_TOO_LARGE);
        assertThatThrownBy(() -> strict.decode(TestImages.jpeg(80, 80)))
                .extracting(e -> ((RejectedException) e).reason()).isEqualTo(RejectionReason.PIXEL_LIMIT_EXCEEDED);
    }

    @Test
    void imageExactlyAtTheLimitsIsAccepted() throws Exception {
        ImageDecoder strict = new ImageDecoder(new ImageLimits(1024 * 1024, 100, 50, 5_000));
        assertThat(strict.decode(TestImages.png(100, 50)).image().getWidth()).isEqualTo(100);
    }

    // ---------- helpers ----------

    private void assertRejected(byte[] bytes, RejectionReason reason) {
        assertThatThrownBy(() -> decoder.decode(bytes))
                .isInstanceOf(RejectedException.class)
                .extracting(e -> ((RejectedException) e).reason())
                .isEqualTo(reason);
    }

    private static JsonNode manifest() throws Exception {
        return new ObjectMapper().readTree(TestImages.resource("/fixtures/exif/manifest.json"));
    }

    /** Same rule as the Pillow script: centroid of strongly red pixels -> quadrant. */
    static String redCorner(BufferedImage img) {
        long sx = 0;
        long sy = 0;
        long n = 0;
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int p = img.getRGB(x, y);
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                if (r > 200 && g < 80 && b < 80) {
                    sx += x;
                    sy += y;
                    n++;
                }
            }
        }
        assertThat(n).as("red pixels found").isPositive();
        double cx = (double) sx / n;
        double cy = (double) sy / n;
        return (cy < img.getHeight() / 2.0 ? "top" : "bottom") + "-" + (cx < img.getWidth() / 2.0 ? "left" : "right");
    }
}
