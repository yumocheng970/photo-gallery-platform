package com.photogallery.gallery.storage;

import java.util.Objects;
import java.util.UUID;

/**
 * The only place S3 keys are built. Keys contain server-generated UUIDs only - never the client's
 * filename - so they cannot be used for path tricks and each upload attempt gets a fresh key.
 */
public final class S3KeyFactory {

    public static final String ORIGINALS_PREFIX = "originals/";
    public static final String PROCESSED_PREFIX = "processed/";

    private S3KeyFactory() {}

    public static String originalKey(UUID albumId, UUID photoId, UUID uploadId) {
        return ORIGINALS_PREFIX + path(albumId, photoId, uploadId) + "/source";
    }

    public static String previewKey(UUID albumId, UUID photoId, UUID uploadId) {
        return PROCESSED_PREFIX + path(albumId, photoId, uploadId) + "/preview.jpg";
    }

    public static String watermarkedKey(UUID albumId, UUID photoId, UUID uploadId) {
        return PROCESSED_PREFIX + path(albumId, photoId, uploadId) + "/watermarked.jpg";
    }

    private static String path(UUID albumId, UUID photoId, UUID uploadId) {
        Objects.requireNonNull(albumId, "albumId");
        Objects.requireNonNull(photoId, "photoId");
        Objects.requireNonNull(uploadId, "uploadId");
        return albumId + "/" + photoId + "/" + uploadId;
    }
}
