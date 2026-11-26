package com.photogallery.imagelambda.image;

import java.awt.geom.AffineTransform;

/**
 * Reads the EXIF Orientation tag (0x0112) from JPEG bytes and builds the transform that makes the image upright.
 *
 * <p>Why this exists: {@code ImageIO} decodes the STORED raster and ignores EXIF orientation (a test proves this with
 * real fixtures), so a phone photo taken in portrait would otherwise come out sideways.
 *
 * <p>Deliberately small and defensive: it walks JPEG marker segments up to Start-Of-Scan, finds the {@code Exif}
 * APP1 segment, and reads IFD0. Any malformed or missing data yields {@link #NORMAL} (1) instead of an error,
 * because a broken EXIF block must not reject an otherwise valid photo.
 */
public final class ExifOrientation {

    public static final int NORMAL = 1;
    private static final int TAG_ORIENTATION = 0x0112;
    private static final int TYPE_SHORT = 3;

    private ExifOrientation() {
    }

    /** @return orientation 1..8, or 1 when absent/malformed/not a JPEG */
    public static int fromJpeg(byte[] jpeg) {
        try {
            return read(jpeg);
        } catch (IndexOutOfBoundsException e) {
            return NORMAL; // truncated or lying lengths: ignore EXIF, never fail the photo for it
        }
    }

    private static int read(byte[] b) {
        if (b.length < 4 || u8(b, 0) != 0xFF || u8(b, 1) != 0xD8) {
            return NORMAL;
        }
        int pos = 2;
        while (pos + 4 <= b.length) {
            if (u8(b, pos) != 0xFF) {
                return NORMAL;
            }
            int marker = u8(b, pos + 1);
            if (marker == 0xFF) { // fill byte
                pos++;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) { // Start of Scan / End of Image: no more metadata
                return NORMAL;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) { // standalone markers, no length
                pos += 2;
                continue;
            }
            int length = u16be(b, pos + 2); // includes the two length bytes
            if (length < 2) {
                return NORMAL;
            }
            int dataStart = pos + 4;
            int dataEnd = pos + 2 + length;
            if (dataEnd > b.length) {
                return NORMAL;
            }
            if (marker == 0xE1 && isExifHeader(b, dataStart, dataEnd)) {
                return fromTiff(b, dataStart + 6, dataEnd);
            }
            pos = dataEnd;
        }
        return NORMAL;
    }

    private static boolean isExifHeader(byte[] b, int start, int end) {
        return end - start >= 6
                && b[start] == 'E' && b[start + 1] == 'x' && b[start + 2] == 'i' && b[start + 3] == 'f'
                && b[start + 4] == 0 && b[start + 5] == 0;
    }

    /** @param tiff offset of the TIFF header; all IFD offsets are relative to it and must stay below {@code end} */
    private static int fromTiff(byte[] b, int tiff, int end) {
        if (tiff + 8 > end) {
            return NORMAL;
        }
        boolean little;
        if (b[tiff] == 'I' && b[tiff + 1] == 'I') {
            little = true;
        } else if (b[tiff] == 'M' && b[tiff + 1] == 'M') {
            little = false;
        } else {
            return NORMAL;
        }
        if (u16(b, tiff + 2, little) != 42) {
            return NORMAL;
        }
        long ifd0 = u32(b, tiff + 4, little);
        if (ifd0 < 8 || tiff + ifd0 + 2 > end) {
            return NORMAL;
        }
        int ifd = (int) (tiff + ifd0);
        int count = u16(b, ifd, little);
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + i * 12;
            if (entry + 12 > end) {
                return NORMAL;
            }
            if (u16(b, entry, little) == TAG_ORIENTATION) {
                if (u16(b, entry + 2, little) != TYPE_SHORT) {
                    return NORMAL;
                }
                int value = u16(b, entry + 8, little); // SHORT value is left-aligned in the 4-byte value field
                return value >= 1 && value <= 8 ? value : NORMAL;
            }
        }
        return NORMAL;
    }

    /** True for 5..8, where the upright image has width and height swapped. */
    public static boolean swapsDimensions(int orientation) {
        return orientation >= 5 && orientation <= 8;
    }

    /**
     * Maps stored-raster coordinates to upright coordinates for a stored image of {@code w x h}.
     * Uses exact quadrant rotations (no floating-point sin/cos), so pixels map 1:1.
     */
    public static AffineTransform transform(int orientation, int w, int h) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);        // mirror horizontal
            case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);       // rotate 180
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);        // mirror vertical
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);         // transpose: (x, y) -> (y, x)
            case 6 -> {                                              // rotate 90 clockwise: (x, y) -> (h - y, x)
                AffineTransform t = AffineTransform.getTranslateInstance(h, 0);
                t.quadrantRotate(1);
                yield t;
            }
            case 7 -> new AffineTransform(0, -1, -1, 0, h, w);       // transverse: (x, y) -> (h - y, w - x)
            case 8 -> {                                              // rotate 90 counter-clockwise: (x, y) -> (y, w - x)
                AffineTransform t = AffineTransform.getTranslateInstance(0, w);
                t.quadrantRotate(-1);
                yield t;
            }
            default -> new AffineTransform();
        };
    }

    private static int u8(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    private static int u16be(byte[] b, int i) {
        return (u8(b, i) << 8) | u8(b, i + 1);
    }

    private static int u16(byte[] b, int i, boolean little) {
        return little ? (u8(b, i + 1) << 8) | u8(b, i) : u16be(b, i);
    }

    private static long u32(byte[] b, int i, boolean little) {
        long v = little
                ? ((long) u8(b, i + 3) << 24) | (u8(b, i + 2) << 16) | (u8(b, i + 1) << 8) | u8(b, i)
                : ((long) u8(b, i) << 24) | (u8(b, i + 1) << 16) | (u8(b, i + 2) << 8) | u8(b, i + 3);
        return v & 0xFFFFFFFFL;
    }
}
