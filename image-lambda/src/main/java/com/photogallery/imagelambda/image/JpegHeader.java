package com.photogallery.imagelambda.image;

import java.util.OptionalInt;

/**
 * Reads the colour component count from a JPEG's Start-Of-Frame (SOFn) header, without decoding any pixels.
 * 1 = greyscale, 3 = YCbCr/RGB, 4 = CMYK or YCCK (Adobe). Used to reject 4-component JPEGs up front: the JDK
 * decodes them, but with approximate colour conversion (see {@code ImageDecoderTest}), which we do not want to
 * show clients as the photographer's image.
 */
public final class JpegHeader {

    private JpegHeader() {
    }

    /** @return the SOF component count, or empty if no frame header is found (not a JPEG, or malformed) */
    public static OptionalInt componentCount(byte[] b) {
        try {
            return scan(b);
        } catch (IndexOutOfBoundsException e) {
            return OptionalInt.empty();
        }
    }

    private static OptionalInt scan(byte[] b) {
        if (b.length < 4 || (b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8) {
            return OptionalInt.empty();
        }
        int pos = 2;
        while (pos + 4 <= b.length) {
            if ((b[pos] & 0xFF) != 0xFF) {
                return OptionalInt.empty();
            }
            int marker = b[pos + 1] & 0xFF;
            if (marker == 0xFF) {
                pos++;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) { // SOS / EOI before any frame header
                return OptionalInt.empty();
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            int length = ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
            if (length < 2) {
                return OptionalInt.empty();
            }
            if (isStartOfFrame(marker)) {
                // segment: length(2) precision(1) height(2) width(2) components(1)
                return OptionalInt.of(b[pos + 9] & 0xFF);
            }
            pos += 2 + length;
        }
        return OptionalInt.empty();
    }

    /** SOF0..SOF15 except DHT (C4), JPG (C8) and DAC (CC), which share the range but are not frame headers. */
    private static boolean isStartOfFrame(int marker) {
        return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }
}
