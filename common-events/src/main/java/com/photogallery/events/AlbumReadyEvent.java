package com.photogallery.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code album.ready}, schema version 1. Written to gallery-service's transactional outbox in the same transaction
 * that marks the album READY, then relayed to Kafka. An album becomes READY at most once, so the stable id is
 * derived from {@code albumId + eventType}; relay retries re-send the same id and consumers deduplicate.
 */
public record AlbumReadyEvent(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        UUID albumId,
        UUID ownerId,
        int photoCount) {

    public static final String EVENT_TYPE = "album.ready";
    public static final int SCHEMA_VERSION = 1;

    public AlbumReadyEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(albumId, "albumId");
        Objects.requireNonNull(ownerId, "ownerId");
    }

    public static AlbumReadyEvent of(UUID albumId, UUID ownerId, int photoCount, Instant occurredAt) {
        return new AlbumReadyEvent(EventIds.forAlbum(albumId, EVENT_TYPE), EVENT_TYPE, SCHEMA_VERSION, occurredAt,
                albumId, ownerId, photoCount);
    }
}
