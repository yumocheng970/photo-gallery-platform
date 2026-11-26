package com.photogallery.imagelambda.image;

/**
 * Resource limits checked BEFORE the full decode. Decoded memory is roughly {@code width * height * 3} bytes for the
 * JPEG raster plus {@code width * height * 4} for the normalized RGB copy, so the default 40 MP limit means an ESTIMATED (not measured) peak
 * of roughly 280 MB for one image, plus the much smaller resized outputs. Size the Lambda's memory for that
 * (decided and measured in Phase 7-lite, not here).
 */
public record ImageLimits(long maxObjectBytes, int maxWidth, int maxHeight, long maxPixels) {

    /** 25 MiB matches gallery-service's default {@code app.upload.max-size-bytes}. */
    public static final ImageLimits DEFAULTS = new ImageLimits(25L * 1024 * 1024, 10_000, 10_000, 40_000_000L);

    public ImageLimits {
        if (maxObjectBytes <= 0 || maxWidth <= 0 || maxHeight <= 0 || maxPixels <= 0) {
            throw new IllegalArgumentException("Image limits must be positive");
        }
    }
}
