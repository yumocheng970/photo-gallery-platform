package com.photogallery.gallery.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.photogallery.gallery.support.IntegrationTestBase;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;

/** The relay retries a failed send (broker rejects/never acks) and marks the row published only after an ack. */
class OutboxRelayIT extends IntegrationTestBase {

    @Test
    void sendFailureLeavesRowUnpublishedWithError_thenPublishesWhenTheTopicExists() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        String topic = "outbox.test." + UUID.randomUUID().toString().substring(0, 8);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox_events (id, album_id, event_type, topic, payload) VALUES (?, ?, 'test.event', ?, ?::jsonb)",
                id, album, topic, "{\"hello\":\"world\"}");

        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT last_error IS NOT NULL FROM outbox_events WHERE id = ?", Boolean.class, id));
        Map<String, Object> row = jdbc.queryForMap("SELECT published_at, attempts FROM outbox_events WHERE id = ?", id);
        assertThat(row.get("published_at")).isNull();
        assertThat((Integer) row.get("attempts")).isGreaterThanOrEqualTo(1);

        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get();
        }
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT published_at IS NOT NULL FROM outbox_events WHERE id = ?", Boolean.class, id));
        assertThat(readTopic(topic, Duration.ofSeconds(10), rs -> !rs.isEmpty()))
                .anySatisfy(r -> {
                    assertThat(r.key()).isEqualTo(album.toString());
                    assertThat(r.value()).contains("world");
                });
    }
}
