package com.photogallery.gallery.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.photogallery.events.EventIds;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.Topics;
import com.photogallery.gallery.support.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;

/** Real Kafka (apache/kafka:3.9.2) + real Postgres: delivery, dedupe, retries and dead-lettering end to end. */
class KafkaPipelineIT extends IntegrationTestBase {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @AfterEach
    void dropFaultInjection() {
        jdbc.execute("DROP TRIGGER IF EXISTS inject_failure ON processed_events");
        jdbc.execute("DROP FUNCTION IF EXISTS inject_failure()");
        jdbc.execute("DROP SEQUENCE IF EXISTS inject_failure_attempts");
    }

    private String alice;

    private UUID uploadedPhoto(UUID albumId) throws Exception {
        UUID photoId = uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), alice)).andExpect(status().isOk());
        return photoId;
    }

    @Autowired
    KafkaListenerEndpointRegistry listenerRegistry;

    @Test
    void listenerContainersRetryAfterAuthenticationFailuresInsteadOfStopping() {
        // A SASL auth/authz failure (e.g. credentials or ACLs briefly missing after a broker restart) must not stop
        // the consumer for good while the Pod stays Ready. Seen in the Strimzi rehearsal before this was configured.
        assertThat(listenerRegistry.getListenerContainers()).isNotEmpty().allSatisfy((MessageListenerContainer c) ->
                assertThat(c.getContainerProperties().getAuthExceptionRetryInterval()).isEqualTo(Duration.ofSeconds(10)));
    }

    @Test
    void processedEventsThroughKafka_finalize_albumReadyPublishedFromOutbox() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID p1 = uploadedPhoto(album);
        UUID p2 = uploadedPhoto(album);
        mvc.perform(auth(post("/api/albums/{id}/finalize", album), alice)).andExpect(jsonPath("$.status").value("FINALIZING"));

        sendEvent(Topics.PHOTO_PROCESSED, album, processedEventFor(p1));
        sendEvent(Topics.PHOTO_PROCESSED, album, processedEventFor(p2));

        await().atMost(WAIT).until(() -> "READY".equals(albumStatus(album)));
        UUID expectedId = EventIds.forAlbum(album, "album.ready");
        List<ConsumerRecord<String, String>> ready = readTopic(Topics.ALBUM_READY, WAIT,
                rs -> rs.stream().anyMatch(r -> r.value().contains(expectedId.toString())));
        ConsumerRecord<String, String> rec = ready.stream()
                .filter(r -> r.value().contains(expectedId.toString())).findFirst().orElseThrow();
        assertThat(rec.key()).isEqualTo(album.toString());
        JsonNode body = json.readTree(rec.value());
        assertThat(body.get("photoCount").asInt()).isEqualTo(2);
        assertThat(body.get("schemaVersion").asInt()).isEqualTo(1);
        await().atMost(WAIT).until(() -> jdbc.queryForObject(
                "SELECT published_at IS NOT NULL FROM outbox_events WHERE album_id = ?", Boolean.class, album));
    }

    @Test
    void duplicateDeliveriesAreAppliedOnce() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        PhotoProcessedEvent e = processedEventFor(photo);
        for (int i = 0; i < 3; i++) {
            sendEvent(Topics.PHOTO_PROCESSED, album, e);
        }
        RecordMetadata last = sendEvent(Topics.PHOTO_PROCESSED, album, e);
        await().atMost(WAIT).until(() -> committedOffset(Topics.PHOTO_PROCESSED, last.partition()) > last.offset());
        assertThat(photoStatus(photo)).isEqualTo("PROCESSED");
        assertThat(processedEventRows()).isEqualTo(1);
    }

    @Test
    void rejectedEventThroughKafkaMarksFailed() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        sendEvent(Topics.PHOTO_REJECTED, album, rejectedEventFor(photo, "UNSUPPORTED_FORMAT"));
        await().atMost(WAIT).until(() -> "FAILED".equals(photoStatus(photo)));
    }

    @Test
    void malformedRecordGoesStraightToDlt_andDoesNotBlockThePartition() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        String marker = "not-json-" + UUID.randomUUID();

        RecordMetadata poison = send(Topics.PHOTO_PROCESSED, album.toString(), marker); // same key -> same partition
        RecordMetadata valid = sendEvent(Topics.PHOTO_PROCESSED, album, processedEventFor(photo));
        assertThat(valid.partition()).isEqualTo(poison.partition());

        await().atMost(WAIT).until(() -> "PROCESSED".equals(photoStatus(photo)));
        ConsumerRecord<String, String> dead = dltRecord(Topics.PHOTO_PROCESSED, marker);
        assertThat(dead.partition()).isEqualTo(poison.partition());
        assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo(Topics.PHOTO_PROCESSED);
        assertThat(header(dead, "kafka_dlt-exception-fqcn")).contains("ListenerExecutionFailedException");
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).isEqualTo(InvalidEventException.class.getName());
        await().atMost(WAIT).until(() -> committedOffset(Topics.PHOTO_PROCESSED, valid.partition()) > valid.offset());
    }

    @Test
    void unknownSchemaVersionAndRejectedTopicPoisonAreDeadLettered() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        String v2 = json.writeValueAsString(processedEventFor(photo)).replace("\"schemaVersion\":1", "\"schemaVersion\":2");
        send(Topics.PHOTO_PROCESSED, album.toString(), v2);
        String badRejected = "{\"eventType\":\"photo.rejected\",\"marker\":\"" + UUID.randomUUID() + "\"}";
        send(Topics.PHOTO_REJECTED, album.toString(), badRejected);

        assertThat(dltRecord(Topics.PHOTO_PROCESSED, "\"schemaVersion\":2").value()).contains(photo.toString());
        dltRecord(Topics.PHOTO_REJECTED, badRejected);
        assertThat(photoStatus(photo)).isEqualTo("UPLOADED");
    }

    @Test
    void transientDbFailureIsRetriedWithBackoff_thenApplied_noDlt() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        PhotoProcessedEvent e = processedEventFor(photo);
        injectDbFailures(e.eventId(), 2); // test config: 1 attempt + 2 retries

        sendEvent(Topics.PHOTO_PROCESSED, album, e);

        await().atMost(WAIT).until(() -> "PROCESSED".equals(photoStatus(photo)));
        assertThat(injectedAttempts()).isEqualTo(3); // failed, failed, succeeded
        assertThat(readTopic(Topics.dlt(Topics.PHOTO_PROCESSED), Duration.ofSeconds(3),
                rs -> false).stream().noneMatch(r -> r.value().contains(e.eventId().toString()))).isTrue();
    }

    @Test
    void persistentDbFailureExhaustsRetries_thenDeadLetters_andCommitsTheOffset() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        PhotoProcessedEvent e = processedEventFor(photo);
        injectDbFailures(e.eventId(), 1_000);

        RecordMetadata sent = sendEvent(Topics.PHOTO_PROCESSED, album, e);

        ConsumerRecord<String, String> dead = dltRecord(Topics.PHOTO_PROCESSED, e.eventId().toString());
        assertThat(header(dead, "kafka_dlt-original-offset")).isNotNull();
        assertThat(injectedAttempts()).isEqualTo(3); // bounded: exactly 1 + max-retries attempts
        await().atMost(WAIT).until(() -> committedOffset(Topics.PHOTO_PROCESSED, sent.partition()) > sent.offset());
        assertThat(photoStatus(photo)).isEqualTo("UPLOADED"); // nothing half-applied
        assertThat(processedEventRows()).isZero();
    }

    // ---------- helpers ----------

    private ConsumerRecord<String, String> dltRecord(String topic, String contains) {
        return readTopic(Topics.dlt(topic), WAIT, rs -> rs.stream().anyMatch(r -> r.value() != null && r.value().contains(contains)))
                .stream().filter(r -> r.value() != null && r.value().contains(contains)).findFirst()
                .orElseThrow(() -> new AssertionError("no DLT record containing " + contains));
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        if (h == null) {
            return null;
        }
        byte[] v = h.value();
        // Spring writes partition/offset headers as binary numbers; only decode text headers as strings.
        return name.endsWith("offset") || name.endsWith("partition") ? "binary(" + v.length + ")" : new String(v, StandardCharsets.UTF_8);
    }

    /**
     * Real database failure, no production test hooks: a trigger on processed_events raises a serialization failure
     * (SQLSTATE 40001, a typical transient error) for one eventId. The attempt counter is a sequence because
     * nextval() survives the rollback of the failing transaction.
     */
    private void injectDbFailures(UUID eventId, int failures) {
        jdbc.execute("CREATE SEQUENCE inject_failure_attempts");
        jdbc.execute("""
                CREATE FUNCTION inject_failure() RETURNS trigger AS $$
                BEGIN
                  IF NEW.event_id = '%s' AND nextval('inject_failure_attempts') <= %d THEN
                    RAISE EXCEPTION 'injected transient failure' USING ERRCODE = '40001';
                  END IF;
                  RETURN NEW;
                END $$ LANGUAGE plpgsql""".formatted(eventId, failures));
        jdbc.execute("CREATE TRIGGER inject_failure BEFORE INSERT ON processed_events FOR EACH ROW EXECUTE FUNCTION inject_failure()");
    }

    private long injectedAttempts() {
        return jdbc.queryForObject("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM inject_failure_attempts", Long.class);
    }
}
