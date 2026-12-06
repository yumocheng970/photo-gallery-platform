package com.photogallery.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.events.AlbumReadyEvent;
import com.photogallery.events.Topics;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * album.ready consumer. Order of operations, chosen so a redelivered event never shows a second notification:
 * <ol>
 *   <li>claim the (albumId, ALBUM_READY) dedupe row with {@code INSERT ... ON CONFLICT DO NOTHING} and commit;</li>
 *   <li>only if this call inserted the row, deliver (MVP: one clear log line);</li>
 *   <li>return, so the container commits the Kafka offset.</li>
 * </ol>
 * Trade-off (documented): a crash between step 1's commit and step 2 loses that one notification instead of
 * duplicating it. A real email channel would instead pass {@code eventId} as the provider's idempotency key.
 */
@Component
public class AlbumReadyNotifier {

    static final String NOTIFICATION_TYPE = "ALBUM_READY";
    private static final Logger log = LoggerFactory.getLogger(AlbumReadyNotifier.class);

    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public AlbumReadyNotifier(ObjectMapper json, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.json = json;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    // groupId must be explicit: otherwise Spring Kafka uses the listener id ("album-ready") as the group id.
    @KafkaListener(id = "album-ready", topics = Topics.ALBUM_READY, groupId = "${spring.kafka.consumer.group-id}")
    public void onAlbumReady(ConsumerRecord<String, String> record) {
        AlbumReadyEvent e = parse(record.value());
        Boolean first = tx.execute(status -> jdbc.update("""
                INSERT INTO notification_deliveries (album_id, notification_type, event_id, owner_id, photo_count)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (album_id, notification_type) DO NOTHING
                """, e.albumId(), NOTIFICATION_TYPE, e.eventId(), e.ownerId(), e.photoCount()) == 1);
        if (Boolean.TRUE.equals(first)) {
            log.info("NOTIFICATION delivered type={} albumId={} ownerId={} photoCount={} eventId={} "
                            + "message=\"Your album is ready: {} watermarked photos can now be viewed by invited clients.\"",
                    NOTIFICATION_TYPE, e.albumId(), e.ownerId(), e.photoCount(), e.eventId(), e.photoCount());
        } else {
            log.info("notification duplicate skipped type={} albumId={} eventId={} partition={} offset={}",
                    NOTIFICATION_TYPE, e.albumId(), e.eventId(), record.partition(), record.offset());
        }
    }

    private AlbumReadyEvent parse(String value) {
        try {
            if (value == null) {
                throw new InvalidEventException("null record value", null);
            }
            AlbumReadyEvent e = json.readValue(value, AlbumReadyEvent.class);
            if (!AlbumReadyEvent.EVENT_TYPE.equals(e.eventType()) || e.schemaVersion() != AlbumReadyEvent.SCHEMA_VERSION) {
                throw new InvalidEventException("Unsupported " + e.eventType() + " v" + e.schemaVersion(), null);
            }
            return e;
        } catch (JsonProcessingException ex) {
            throw new InvalidEventException("Unparseable album.ready: " + ex.getOriginalMessage(), ex);
        }
    }
}
