package com.photogallery.events;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * Stable event identities (spec §5): the same {@code photoId + uploadId + eventType} always yields the same
 * {@code eventId}, so a retried Lambda invocation or a duplicate S3 event re-publishes an event that consumers
 * deduplicate, instead of looking like a new one. A new upload attempt has a new {@code uploadId} and therefore a
 * different id, so dedupe never suppresses a legitimate re-upload.
 *
 * <p>Uses a name-based (type 3, MD5) UUID. That is for determinism, not security: event ids are not secrets.
 */
public final class EventIds {

    private static final String NAMESPACE = "photo-gallery";

    private EventIds() {
    }

    public static UUID stable(UUID photoId, UUID uploadId, String eventType) {
        Objects.requireNonNull(photoId, "photoId");
        Objects.requireNonNull(uploadId, "uploadId");
        Objects.requireNonNull(eventType, "eventType");
        String name = NAMESPACE + ":" + eventType + ":" + photoId + ":" + uploadId;
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }

    /** For album-level events that happen at most once per album (e.g. {@code album.ready}). */
    public static UUID forAlbum(UUID albumId, String eventType) {
        Objects.requireNonNull(albumId, "albumId");
        Objects.requireNonNull(eventType, "eventType");
        String name = NAMESPACE + ":" + eventType + ":album:" + albumId;
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }
}
