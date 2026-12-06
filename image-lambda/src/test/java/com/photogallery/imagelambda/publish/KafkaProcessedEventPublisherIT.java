package com.photogallery.imagelambda.publish;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import com.photogallery.events.Topics;
import com.photogallery.imagelambda.log.StructuredLog;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** The production publisher against a real broker (apache/kafka:3.9.2, auto topic creation off). */
class KafkaProcessedEventPublisherIT {

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.2"))
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    static KafkaProcessedEventPublisher publisher;
    final List<String> logs = new ArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(Topics.PHOTO_PROCESSED, 3, (short) 1),
                    new NewTopic(Topics.PHOTO_REJECTED, 3, (short) 1))).all().get();
        }
        publisher = KafkaProcessedEventPublisher.create(KAFKA.getBootstrapServers(), Duration.ofSeconds(15),
                new StructuredLog(s -> { }, Clock.systemUTC()));
    }

    @AfterAll
    static void stop() {
        publisher.close();
        KAFKA.stop();
    }

    @Test
    void publishesBothEventTypesKeyedByAlbum_onTheirOwnTopics() throws Exception {
        UUID album = UUID.randomUUID();
        UUID photo = UUID.randomUUID();
        UUID upload = UUID.randomUUID();
        String base = album + "/" + photo + "/" + upload;
        PhotoProcessedEvent processed = PhotoProcessedEvent.of(album, photo, upload, "originals/" + base + "/source",
                "processed/" + base + "/preview.jpg", "processed/" + base + "/watermarked.jpg", Instant.now());
        PhotoRejectedEvent rejected = PhotoRejectedEvent.of(album, UUID.randomUUID(), UUID.randomUUID(),
                "originals/x", "DECODE_FAILED", "truncated", Instant.now());

        publisher.publish(processed);
        publisher.publish(processed); // a Lambda retry: same eventId again (consumers dedupe)
        publisher.publish(rejected);

        List<ConsumerRecord<String, String>> p = readAll(Topics.PHOTO_PROCESSED, 2);
        assertThat(p).hasSize(2).allSatisfy(r -> assertThat(r.key()).isEqualTo(album.toString()));
        assertThat(p.get(0).partition()).isEqualTo(p.get(1).partition());
        assertThat(StructuredLog.JSON.readValue(p.get(0).value(), PhotoProcessedEvent.class)).isEqualTo(processed);

        List<ConsumerRecord<String, String>> r = readAll(Topics.PHOTO_REJECTED, 1);
        assertThat(StructuredLog.JSON.readValue(r.get(0).value(), PhotoRejectedEvent.class)).isEqualTo(rejected);
    }

    @Test
    void unreachableBrokerFailsWithinTheTimeoutInsteadOfReportingSuccess() {
        // Nothing listens on this port: no ack can ever arrive.
        try (KafkaProcessedEventPublisher dead = KafkaProcessedEventPublisher.create("127.0.0.1:1",
                Duration.ofSeconds(3), new StructuredLog(s -> { }, Clock.systemUTC()))) {
            long start = System.nanoTime();
            PhotoRejectedEvent e = PhotoRejectedEvent.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    "originals/x", "DECODE_FAILED", null, Instant.now());
            assertThatThrownBy(() -> dead.publish(e))
                    .isInstanceOf(KafkaProcessedEventPublisher.EventPublishException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(15));
        }
    }

    private static List<ConsumerRecord<String, String>> readAll(String topic, int expected) {
        List<ConsumerRecord<String, String>> out = new ArrayList<>();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()))) {
            List<TopicPartition> parts = c.partitionsFor(topic).stream()
                    .map(pi -> new TopicPartition(topic, pi.partition())).toList();
            c.assign(parts);
            c.seekToBeginning(parts);
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (out.size() < expected && System.nanoTime() < deadline) {
                c.poll(Duration.ofMillis(200)).forEach(out::add);
            }
        }
        out.sort((a, b) -> Long.compare(a.offset(), b.offset()));
        return out;
    }
}
