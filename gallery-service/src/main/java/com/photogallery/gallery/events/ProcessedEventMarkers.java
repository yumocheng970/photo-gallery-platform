package com.photogallery.gallery.events;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Consumer dedupe markers. {@code INSERT ... ON CONFLICT DO NOTHING} plus the row count, never "insert and catch the
 * unique violation": in PostgreSQL a failed statement aborts the whole transaction (CLAUDE.md rule 5).
 */
@Repository
public class ProcessedEventMarkers {

    private final JdbcTemplate jdbc;

    public ProcessedEventMarkers(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if this is the first time the event is seen; false for a duplicate. */
    public boolean markFirstSeen(UUID eventId, String eventType, UUID albumId, UUID photoId, UUID uploadId) {
        int rows = jdbc.update("""
                INSERT INTO processed_events (event_id, event_type, album_id, photo_id, upload_id)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, eventType, albumId, photoId, uploadId);
        return rows == 1;
    }
}
