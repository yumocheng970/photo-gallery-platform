package com.photogallery.imagelambda.key;

import java.util.Optional;
import java.util.UUID;

/**
 * A parsed original upload key: exactly {@code originals/{albumId}/{photoId}/{uploadId}/source}, matching
 * gallery-service's {@code S3KeyFactory}. Anything else (other prefixes, extra segments, non-canonical UUIDs,
 * {@code processed/} keys) is not an original and must never be processed.
 */
public record OriginalKey(UUID albumId, UUID photoId, UUID uploadId) {

    public static final String PREFIX = "originals/";
    private static final String SUFFIX = "source";

    /** @param key the URL-DECODED object key from the S3 event */
    public static Optional<OriginalKey> parse(String key) {
        if (key == null || !key.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String[] parts = key.split("/", -1);
        if (parts.length != 5 || !parts[4].equals(SUFFIX)) {
            return Optional.empty();
        }
        Optional<UUID> album = canonicalUuid(parts[1]);
        Optional<UUID> photo = canonicalUuid(parts[2]);
        Optional<UUID> upload = canonicalUuid(parts[3]);
        if (album.isEmpty() || photo.isEmpty() || upload.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new OriginalKey(album.get(), photo.get(), upload.get()));
    }

    public String key() {
        return PREFIX + albumId + "/" + photoId + "/" + uploadId + "/" + SUFFIX;
    }

    /** Accepts only the lowercase canonical form gallery-service writes, so one photo has exactly one key spelling. */
    private static Optional<UUID> canonicalUuid(String s) {
        try {
            UUID id = UUID.fromString(s);
            return id.toString().equals(s) ? Optional.of(id) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
