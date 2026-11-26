package com.photogallery.events;

/** Kafka topic names. Both topics are keyed by {@code albumId} (spec §5). Topics are not created in Phase 2. */
public final class Topics {

    public static final String PHOTO_PROCESSED = "photo.processed";
    public static final String ALBUM_READY = "album.ready";

    private Topics() {
    }
}
