package com.photogallery.gallery.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import org.springframework.stereotype.Component;

/**
 * Parses record values explicitly (the producer is a plain-Java Lambda, so there are no Spring type headers).
 * Anything that cannot be a valid v1 event becomes {@link InvalidEventException}, i.e. a dead letter, not a retry.
 */
@Component
public class PhotoEventParser {

    private final ObjectMapper json;

    public PhotoEventParser(ObjectMapper json) {
        this.json = json;
    }

    public PhotoProcessedEvent processed(String value) {
        PhotoProcessedEvent e = read(value, PhotoProcessedEvent.class);
        check(e.eventType(), PhotoProcessedEvent.EVENT_TYPE, e.schemaVersion(), PhotoProcessedEvent.SCHEMA_VERSION);
        return e;
    }

    public PhotoRejectedEvent rejected(String value) {
        PhotoRejectedEvent e = read(value, PhotoRejectedEvent.class);
        check(e.eventType(), PhotoRejectedEvent.EVENT_TYPE, e.schemaVersion(), PhotoRejectedEvent.SCHEMA_VERSION);
        if (e.reason().isBlank() || e.reason().length() > 64) {
            throw new InvalidEventException("reason must be 1-64 characters");
        }
        return e;
    }

    private <T> T read(String value, Class<T> type) {
        if (value == null || value.isBlank()) {
            throw new InvalidEventException("Empty or null record value");
        }
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            // Includes record-constructor null checks (wrapped by Jackson). Message only, never the payload.
            throw new InvalidEventException("Unparseable " + type.getSimpleName() + ": " + e.getOriginalMessage(), e);
        }
    }

    private static void check(String eventType, String expectedType, int version, int expectedVersion) {
        if (!expectedType.equals(eventType)) {
            throw new InvalidEventException("eventType " + eventType + " on the " + expectedType + " topic");
        }
        if (version != expectedVersion) {
            throw new InvalidEventException("Unsupported schemaVersion " + version + " for " + expectedType);
        }
    }
}
