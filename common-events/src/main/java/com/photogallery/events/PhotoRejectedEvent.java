package com.photogallery.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code photo.rejected}, schema version 1. Emitted by image-lambda when an original can NEVER be processed (not a
 * JPEG/PNG, corrupt, too large, ...). Transient failures never produce this event: they make Lambda retry instead.
 * Only emitted when the key parses as {@code originals/{albumId}/{photoId}/{uploadId}/source}; records without ids
 * (wrong bucket, foreign key) are only logged.
 *
 * @param reason a {@code RejectionReason} name from image-lambda, e.g. {@code UNSUPPORTED_FORMAT}
 * @param detail short human-readable diagnostic; never contains image data or credentials
 */
public record PhotoRejectedEvent(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        UUID albumId,
        UUID photoId,
        UUID uploadId,
        String originalKey,
        String reason,
        String detail) {

    public static final String EVENT_TYPE = "photo.rejected";
    public static final int SCHEMA_VERSION = 1;

    public PhotoRejectedEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(albumId, "albumId");
        Objects.requireNonNull(photoId, "photoId");
        Objects.requireNonNull(uploadId, "uploadId");
        Objects.requireNonNull(originalKey, "originalKey");
        Objects.requireNonNull(reason, "reason");
    }

    public static PhotoRejectedEvent of(UUID albumId, UUID photoId, UUID uploadId, String originalKey, String reason,
                                        String detail, Instant occurredAt) {
        return new PhotoRejectedEvent(EventIds.stable(photoId, uploadId, EVENT_TYPE), EVENT_TYPE, SCHEMA_VERSION,
                occurredAt, albumId, photoId, uploadId, originalKey, reason, detail);
    }
}
