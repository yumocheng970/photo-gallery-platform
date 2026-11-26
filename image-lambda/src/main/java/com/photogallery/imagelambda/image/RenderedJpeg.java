package com.photogallery.imagelambda.image;

/** An encoded, watermarked JPEG output. */
public record RenderedJpeg(byte[] bytes, int width, int height) {
}
