package com.photogallery.imagelambda.image;

import java.awt.image.BufferedImage;

/**
 * An upright, opaque {@code TYPE_INT_RGB} image ready for resizing.
 *
 * @param format       detected from the bytes ("jpeg" or "png"), never from the declared Content-Type
 * @param storedWidth  width of the stored raster, as read from the header
 * @param storedHeight height of the stored raster, as read from the header
 * @param orientation  EXIF orientation that was applied (1 = none)
 */
public record DecodedImage(BufferedImage image, String format, int storedWidth, int storedHeight, int orientation) {
}
