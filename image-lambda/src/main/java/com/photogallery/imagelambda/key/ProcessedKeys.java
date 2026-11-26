package com.photogallery.imagelambda.key;

/**
 * Deterministic output keys, derived only from the ids in the original key (never from a client filename):
 * {@code processed/{albumId}/{photoId}/{uploadId}/preview.jpg} and {@code .../watermarked.jpg}.
 * A retry or duplicate event therefore overwrites the same two objects instead of creating new ones.
 */
public record ProcessedKeys(String previewKey, String watermarkedKey) {

    public static final String PREFIX = "processed/";

    public ProcessedKeys {
        requireProcessedPrefix(previewKey);
        requireProcessedPrefix(watermarkedKey);
    }

    public static ProcessedKeys of(OriginalKey original) {
        String base = PREFIX + original.albumId() + "/" + original.photoId() + "/" + original.uploadId() + "/";
        return new ProcessedKeys(base + "preview.jpg", base + "watermarked.jpg");
    }

    /** Guard for rule 7: this function writes only under processed/, never originals/. */
    public static String requireProcessedPrefix(String key) {
        if (key == null || !key.startsWith(PREFIX) || key.contains("..")) {
            throw new IllegalArgumentException("Refusing to write outside processed/: " + key);
        }
        return key;
    }
}
