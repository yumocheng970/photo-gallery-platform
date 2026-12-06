package com.photogallery.gallery.events;

/**
 * A Kafka record that can never be applied: malformed JSON, missing fields, unknown schema version, wrong event
 * type, or processed keys that contradict the photo row. Registered as NOT retryable, so the record goes straight to
 * its dead-letter topic instead of blocking the partition with pointless retries.
 */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }

    public InvalidEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
