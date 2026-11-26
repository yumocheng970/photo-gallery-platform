package com.photogallery.imagelambda.image;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import net.coobird.thumbnailator.Thumbnails;

/**
 * Resize (never upscale, keep aspect ratio) -> watermark -> encode as baseline JPEG.
 *
 * <p>Re-encoding from pixels writes NO metadata, so EXIF from the original (camera serial, GPS location) is never
 * copied into what clients receive. Both outputs are watermarked; clients never get an unwatermarked image.
 */
public class ImageRenderer {

    /** Grid thumbnail (spec §3.1: longest side ~400px). */
    public static final int PREVIEW_MAX_SIDE = 400;
    /** Single-photo view (spec §3.1: longest side ~2048px). */
    public static final int DISPLAY_MAX_SIDE = 2048;
    static final float JPEG_QUALITY = 0.85f;

    private final Watermark watermark;

    public ImageRenderer(Watermark watermark) {
        this.watermark = watermark;
    }

    public RenderedJpeg render(BufferedImage upright, int maxSide) {
        int w = upright.getWidth();
        int h = upright.getHeight();
        double scale = Math.min(1.0, (double) maxSide / Math.max(w, h));
        int tw = Math.max(1, (int) Math.round(w * scale));
        int th = Math.max(1, (int) Math.round(h * scale));

        BufferedImage resized = resize(upright, tw, th);
        watermark.applyTo(resized);
        return new RenderedJpeg(encodeJpeg(resized), tw, th);
    }

    private static BufferedImage resize(BufferedImage src, int tw, int th) {
        try {
            // Thumbnailator does progressive bilinear downscaling (better than one big drawImage step).
            // Always returns a new image, so the shared upright source is never modified by the watermark.
            return Thumbnails.of(src)
                    .size(tw, th)
                    .keepAspectRatio(false) // dimensions already computed above with the aspect ratio kept
                    .imageType(BufferedImage.TYPE_INT_RGB)
                    .asBufferedImage();
        } catch (IOException e) {
            throw new UncheckedIOException("In-memory resize failed", e);
        }
    }

    static byte[] encodeJpeg(BufferedImage img) {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(out);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new IIOImage(img, null, null), param); // null metadata: nothing carried over
        } catch (IOException e) {
            throw new UncheckedIOException("In-memory JPEG encode failed", e);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
