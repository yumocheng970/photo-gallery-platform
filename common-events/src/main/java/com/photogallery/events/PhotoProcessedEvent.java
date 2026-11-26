package com.photogallery.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code photo.processed}, schema version 1. Emitted by image-lambda only after BOTH processed objects were written.
 * The consumer (Phase 3) validates albumId/photoId/uploadId and the keys against its own DB rows; it never trusts
 * these fields blindly.
 *
 * <p>{@code occurredAt} is when this attempt finished, so it can differ between retries; {@code eventId} cannot.
 */
public record PhotoProcessedEvent(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        UUID albumId,
        UUID photoId,
        UUID uploadId,
        String originalKey,
        String previewKey,
        String watermarkedKey) {

    public static final String EVENT_TYPE = "photo.processed";
    public static final int SCHEMA_VERSION = 1;

    public PhotoProcessedEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(albumId, "albumId");
        Objects.requireNonNull(photoId, "photoId");
        Objects.requireNonNull(uploadId, "uploadId");
        Objects.requireNonNull(originalKey, "originalKey");
        Objects.requireNonNull(previewKey, "previewKey");
        Objects.requireNonNull(watermarkedKey, "watermarkedKey");
    }

    public static PhotoProcessedEvent of(UUID albumId, UUID photoId, UUID uploadId, String originalKey,
                                         String previewKey, String watermarkedKey, Instant occurredAt) {
        return new PhotoProcessedEvent(EventIds.stable(photoId, uploadId, EVENT_TYPE), EVENT_TYPE, SCHEMA_VERSION,
                occurredAt, albumId, photoId, uploadId, originalKey, previewKey, watermarkedKey);
    }
}
