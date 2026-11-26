package com.photogallery.imagelambda.image;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import javax.imageio.ImageIO;

/**
 * Composites a pre-rendered PNG (generated once by {@code scripts/fixtures/generate_image_fixtures.py}) over the
 * image. No text is drawn at runtime, so the function never depends on system fonts/fontconfig, which minimal
 * runtimes may not have. Trade-off: the watermark text is fixed, not per photographer.
 *
 * <p>Placement: centred, scaled to {@value #WIDTH_FRACTION} of the image width (or less, if that would make it taller
 * than {@value #MAX_HEIGHT_FRACTION} of the image height), drawn at {@value #OPACITY} opacity.
 */
public class Watermark {

    public static final String RESOURCE = "/watermark/proof-watermark.png";
    static final float OPACITY = 0.45f;
    static final double WIDTH_FRACTION = 0.8;
    static final double MAX_HEIGHT_FRACTION = 0.3;

    private final BufferedImage mark;

    public Watermark(BufferedImage mark) {
        this.mark = mark;
    }

    public static Watermark fromClasspath() {
        try (InputStream in = Watermark.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing watermark resource " + RESOURCE);
            }
            BufferedImage img = ImageIO.read(in);
            if (img == null) {
                throw new IllegalStateException("Watermark resource is not a readable PNG");
            }
            return new Watermark(img);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Draws onto {@code target} in place. */
    public void applyTo(BufferedImage target) {
        double scale = Math.min(
                target.getWidth() * WIDTH_FRACTION / mark.getWidth(),
                target.getHeight() * MAX_HEIGHT_FRACTION / mark.getHeight());
        int w = Math.max(1, (int) Math.round(mark.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(mark.getHeight() * scale));
        int x = (target.getWidth() - w) / 2;
        int y = (target.getHeight() - h) / 2;

        Graphics2D g = target.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, OPACITY));
            g.drawImage(mark, x, y, w, h, null);
        } finally {
            g.dispose();
        }
    }
}
