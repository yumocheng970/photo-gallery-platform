package com.photogallery.gallery.events;

/** Where a Kafka record came from; carried into logs so a conflict or discard can be traced to its exact offset. */
public record RecordRef(String topic, int partition, long offset) {

    public static final RecordRef NONE = new RecordRef("none", -1, -1);
}
