package com.photogallery.gallery.outbox;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import com.photogallery.gallery.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Relays committed outbox rows to Kafka. Three steps, so no network call ever runs while a DB lock is held
 * (CLAUDE.md rule 3):
 * <ol>
 *   <li>claim: one short statement leases a batch ({@code FOR UPDATE SKIP LOCKED}, so several replicas never claim
 *       the same row at the same time) and commits immediately;</li>
 *   <li>send each row and wait for the broker ack ({@code acks=all}, idempotent producer), with no transaction open;</li>
 *   <li>mark {@code published_at} only after the ack. On failure the lease simply expires and the row is retried.</li>
 * </ol>
 * Delivery is at-least-once: if the process dies between the ack and step 3, or a lease expires mid-send, the
 * same event (same eventId) is sent again; notification-worker deduplicates.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final AppProperties.Outbox props;

    public OutboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, AppProperties props) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.props = props.outbox();
    }

    record Claimed(UUID id, String albumId, String topic, String payload) {}

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval}")
    public void relayOnce() {
        List<Claimed> batch;
        try {
            batch = claim();
        } catch (RuntimeException e) {
            log.warn("outbox claim failed (DB unavailable?): {}", e.getMessage());
            return;
        }
        for (Claimed row : batch) {
            try {
                kafka.send(row.topic(), row.albumId(), row.payload())
                        .get(props.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                recordFailure(row, e);
                continue;
            }
            markPublished(row);
        }
    }

    private List<Claimed> claim() {
        return jdbc.query("""
                UPDATE outbox_events
                   SET claimed_until = now() + make_interval(secs => ?), attempts = attempts + 1
                 WHERE id IN (SELECT id FROM outbox_events
                               WHERE published_at IS NULL AND (claimed_until IS NULL OR claimed_until < now())
                               ORDER BY created_at
                               LIMIT ?
                               FOR UPDATE SKIP LOCKED)
                RETURNING id, album_id, topic, payload::text
                """,
                (rs, i) -> new Claimed(rs.getObject("id", UUID.class), rs.getString("album_id"), rs.getString("topic"),
                        rs.getString("payload")),
                (double) props.lease().toSeconds(), props.batchSize());
    }

    private void markPublished(Claimed row) {
        try {
            jdbc.update("UPDATE outbox_events SET published_at = now(), claimed_until = NULL, last_error = NULL "
                    + "WHERE id = ? AND published_at IS NULL", row.id());
            log.info("outbox published id={} topic={} key={}", row.id(), row.topic(), row.albumId());
        } catch (RuntimeException e) {
            // Sent but not marked: the lease expires and the event is re-sent (duplicate, same eventId).
            log.warn("outbox sent but mark failed id={}; it will be re-sent: {}", row.id(), e.getMessage());
        }
    }

    private void recordFailure(Claimed row, Exception e) {
        String msg = (e.getCause() != null ? e.getCause() : e).toString();
        log.warn("outbox send failed id={} topic={}; retry after lease {}: {}", row.id(), row.topic(), props.lease(), msg);
        try {
            jdbc.update("UPDATE outbox_events SET last_error = left(?, 500) WHERE id = ?", msg, row.id());
        } catch (RuntimeException ignored) {
            // DB also down; the lease still expires and the row is retried.
        }
    }

    /** Test/ops helper: count of rows not yet acknowledged by Kafka. */
    public long pendingCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class);
        return n == null ? 0 : n;
    }
}
