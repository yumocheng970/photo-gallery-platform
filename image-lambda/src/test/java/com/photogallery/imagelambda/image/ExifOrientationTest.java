package com.photogallery.imagelambda.image;

import static org.assertj.core.api.Assertions.assertThat;

import com.photogallery.imagelambda.support.TestImages;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Parser tests. Pixel-level orientation results are tested in {@link ImageDecoderTest} with the real fixtures. */
class ExifOrientationTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    void readsTheTagFromRealFixtures(int orientation) {
        // Fixtures were written by Pillow (big-endian "MM" TIFF header).
        byte[] jpeg = TestImages.resource("/fixtures/exif/orientation-" + orientation + ".jpg");
        assertThat(ExifOrientation.fromJpeg(jpeg)).isEqualTo(orientation);
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 6, 8})
    void readsLittleEndianExifToo(int orientation) {
        assertThat(ExifOrientation.fromJpeg(withApp1(exifTiff(true, orientation)))).isEqualTo(orientation);
    }

    @Test
    void jpegWithoutExifIsNormal() {
        assertThat(ExifOrientation.fromJpeg(TestImages.jpeg(10, 10))).isEqualTo(1);
    }

    @Test
    void nonJpegAndGarbageAreNormal() {
        assertThat(ExifOrientation.fromJpeg(TestImages.png(10, 10))).isEqualTo(1);
        assertThat(ExifOrientation.fromJpeg(new byte[0])).isEqualTo(1);
        assertThat(ExifOrientation.fromJpeg(new byte[] {(byte) 0xFF, (byte) 0xD8})).isEqualTo(1);
    }

    @Test
    void outOfRangeValueIsNormal() {
        assertThat(ExifOrientation.fromJpeg(withApp1(exifTiff(false, 9)))).isEqualTo(1);
        assertThat(ExifOrientation.fromJpeg(withApp1(exifTiff(false, 0)))).isEqualTo(1);
    }

    @Test
    void truncatedOrLyingSegmentsNeverThrow() {
        byte[] good = TestImages.resource("/fixtures/exif/orientation-6.jpg");
        for (int len = 0; len < 200 && len < good.length; len++) {
            int result = ExifOrientation.fromJpeg(Arrays.copyOf(good, len));
            assertThat(result).isBetween(1, 8);
        }
        // IFD offset pointing far outside the segment
        byte[] tiff = exifTiff(true, 6);
        ByteBuffer.wrap(tiff).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 0x7FFFFFF0);
        assertThat(ExifOrientation.fromJpeg(withApp1(tiff))).isEqualTo(1);
    }

    /** Minimal TIFF block: header + IFD0 with a single Orientation entry. */
    private static byte[] exifTiff(boolean little, int orientation) {
        ByteBuffer b = ByteBuffer.allocate(8 + 2 + 12 + 4).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        b.put(little ? (byte) 'I' : (byte) 'M').put(little ? (byte) 'I' : (byte) 'M');
        b.putShort((short) 42).putInt(8);
        b.putShort((short) 1);                                 // one entry
        b.putShort((short) 0x0112).putShort((short) 3).putInt(1);
        b.putShort((short) orientation).putShort((short) 0);  // SHORT value, left-aligned
        b.putInt(0);                                           // no next IFD
        return b.array();
    }

    /** SOI + APP1("Exif\0\0" + tiff) + the rest of a real JPEG (after its own SOI). */
    private static byte[] withApp1(byte[] tiff) {
        byte[] jpeg = TestImages.jpeg(8, 8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8);
        out.write(0xFF);
        out.write(0xE1);
        int len = 2 + 6 + tiff.length;
        out.write(len >> 8);
        out.write(len & 0xFF);
        out.writeBytes(new byte[] {'E', 'x', 'i', 'f', 0, 0});
        out.writeBytes(tiff);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }
}
