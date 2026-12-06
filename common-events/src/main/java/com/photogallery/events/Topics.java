package com.photogallery.events;

/**
 * Kafka topic names (spec §5). Every topic is keyed by {@code albumId}, has 3 partitions, and has a dead-letter
 * topic {@code <topic>.DLT} with the same partition count (records keep their partition number in the DLT).
 * Topics are created explicitly (broker auto-creation is disabled), never by the applications.
 */
public final class Topics {

    public static final String PHOTO_PROCESSED = "photo.processed";
    public static final String PHOTO_REJECTED = "photo.rejected";
    public static final String ALBUM_READY = "album.ready";

    public static final String DLT_SUFFIX = ".DLT";

    private Topics() {
    }

    public static String dlt(String topic) {
        return topic + DLT_SUFFIX;
    }
}
