package com.photogallery.gallery.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Inserts an outbox row inside the CALLER's transaction (the one that changed the state being announced), so the
 * state change and the event commit or roll back together. Duplicate-safe via {@code ON CONFLICT DO NOTHING} on both
 * the id and the one-event-per-album constraint.
 */
@Repository
public class OutboxWriter {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public OutboxWriter(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** @return true if a row was inserted; false if this album already has an event of this type. */
    public boolean append(UUID eventId, UUID albumId, String eventType, String topic, Object payload) {
        String body;
        try {
            body = json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize outbox payload " + eventType, e);
        }
        int rows = jdbc.update("""
                INSERT INTO outbox_events (id, album_id, event_type, topic, payload)
                VALUES (?, ?, ?, ?, ?::jsonb)
                ON CONFLICT DO NOTHING
                """, eventId, albumId, eventType, topic, body);
        return rows == 1;
    }
}
