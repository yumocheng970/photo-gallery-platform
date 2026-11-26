package com.photogallery.imagelambda.image;

import com.photogallery.imagelambda.RejectedException;
import com.photogallery.imagelambda.RejectionReason;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.event.IIOReadWarningListener;
import javax.imageio.stream.ImageInputStream;

/**
 * Turns untrusted bytes into an upright RGB image, or a permanent {@link RejectedException}. Order matters:
 * <ol>
 *   <li>Detect the format from the bytes themselves (magic numbers via ImageIO's reader SPIs). Only JPEG and PNG.</li>
 *   <li>JPEG only: reject 4-component (CMYK/YCCK) frames from the SOF header ({@link JpegHeader}); the JDK would
 *       decode them with approximate colours.</li>
 *   <li>Read width/height from the header only, and enforce {@link ImageLimits} BEFORE any pixel buffer is
 *       allocated. A tiny file can declare 100,000 x 100,000 pixels, which would need ~40 GB once decoded.</li>
 *   <li>Decode. Any decoder warning (e.g. "premature end of JPEG", which ImageIO otherwise papers over with grey
 *       pixels) is treated as corruption.</li>
 *   <li>Apply EXIF orientation (ImageIO does NOT) and flatten to opaque RGB in ONE copy, to bound peak memory.</li>
 * </ol>
 */
public class ImageDecoder {

    private static final Set<String> ACCEPTED_FORMATS = Set.of("jpeg", "png");

    static {
        // Decode in memory only; never spill to a temp-file cache (/tmp is small and shared on Lambda).
        ImageIO.setUseCache(false);
    }

    private final ImageLimits limits;

    public ImageDecoder(ImageLimits limits) {
        this.limits = limits;
    }

    public DecodedImage decode(byte[] bytes) throws RejectedException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (in == null) {
                throw new RejectedException(RejectionReason.UNSUPPORTED_FORMAT, "No image input stream for bytes");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new RejectedException(RejectionReason.UNSUPPORTED_FORMAT, "Bytes are not a recognized image format");
            }
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!ACCEPTED_FORMATS.contains(format)) {
                    throw new RejectedException(RejectionReason.UNSUPPORTED_FORMAT, "Detected format '" + format + "' is not JPEG/PNG");
                }
                if (format.equals("jpeg")) {
                    rejectUnsupportedColorSpace(bytes);
                }
                // seekForwardOnly + ignoreMetadata: we parse EXIF ourselves and never need ImageIO's metadata trees.
                reader.setInput(in, true, true);

                int width = header(() -> reader.getWidth(0));
                int height = header(() -> reader.getHeight(0));
                checkLimits(width, height);

                List<String> warnings = new ArrayList<>();
                reader.addIIOReadWarningListener(collect(warnings));
                BufferedImage raw = decodePixels(reader);
                if (!warnings.isEmpty()) {
                    throw new RejectedException(RejectionReason.DECODE_FAILED, "Decoder warnings: " + warnings);
                }

                int orientation = format.equals("jpeg") ? ExifOrientation.fromJpeg(bytes) : ExifOrientation.NORMAL;
                return new DecodedImage(normalize(raw, orientation), format, width, height, orientation);
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            // ByteArrayInputStream-backed streams do not fail on I/O; this is malformed data.
            throw new RejectedException(RejectionReason.DECODE_FAILED, "Cannot read image: " + e.getMessage(), e);
        }
    }

    private static void rejectUnsupportedColorSpace(byte[] bytes) throws RejectedException {
        OptionalInt components = JpegHeader.componentCount(bytes);
        if (components.isPresent() && components.getAsInt() == 4) {
            throw new RejectedException(RejectionReason.UNSUPPORTED_COLOR_SPACE,
                    "4-component JPEG (CMYK/YCCK) is not supported; export the photo as sRGB");
        }
        // Absent/malformed frame header: ImageIO's header read below rejects it as DECODE_FAILED.
    }

    private void checkLimits(int width, int height) throws RejectedException {
        if (width <= 0 || height <= 0) {
            throw new RejectedException(RejectionReason.DECODE_FAILED, "Invalid dimensions " + width + "x" + height);
        }
        if (width > limits.maxWidth() || height > limits.maxHeight()) {
            throw new RejectedException(RejectionReason.DIMENSIONS_TOO_LARGE,
                    width + "x" + height + " exceeds " + limits.maxWidth() + "x" + limits.maxHeight());
        }
        long pixels = (long) width * height;
        if (pixels > limits.maxPixels()) {
            throw new RejectedException(RejectionReason.PIXEL_LIMIT_EXCEEDED,
                    width + "x" + height + " = " + pixels + " pixels exceeds " + limits.maxPixels());
        }
    }

    private static BufferedImage decodePixels(ImageReader reader) throws RejectedException {
        try {
            return reader.read(0);
        } catch (IOException e) {
            // (CMYK/YCCK never get here: rejectUnsupportedColorSpace runs before decoding.)
            throw new RejectedException(RejectionReason.DECODE_FAILED, "Cannot decode pixels: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            // The JDK decoders can throw unchecked exceptions on crafted input; that is still bad data, not a bug here.
            throw new RejectedException(RejectionReason.DECODE_FAILED,
                    "Decoder failed: " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    /** Upright + opaque in one pass: draw the raw raster through the orientation transform onto a white canvas. */
    static BufferedImage normalize(BufferedImage raw, int orientation) {
        int w = raw.getWidth();
        int h = raw.getHeight();
        boolean swap = ExifOrientation.swapsDimensions(orientation);
        BufferedImage out = new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(Color.WHITE); // transparent PNG areas become white, not black
            g.fillRect(0, 0, out.getWidth(), out.getHeight());
            // Quadrant transforms map pixels 1:1; nearest neighbour keeps them exact.
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g.drawImage(raw, ExifOrientation.transform(orientation, w, h), null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private interface HeaderRead {
        int get() throws IOException;
    }

    private static int header(HeaderRead read) throws RejectedException {
        try {
            return read.get();
        } catch (IOException | RuntimeException e) {
            throw new RejectedException(RejectionReason.DECODE_FAILED, "Cannot read image header: " + e.getMessage(), e);
        }
    }

    private static IIOReadWarningListener collect(List<String> warnings) {
        return (source, warning) -> warnings.add(warning);
    }
}
