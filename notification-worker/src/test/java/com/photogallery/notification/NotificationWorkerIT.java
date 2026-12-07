package com.photogallery.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.events.AlbumReadyEvent;
import com.photogallery.events.Topics;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class NotificationWorkerIT {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16.16"));
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.2"))
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    static {
        POSTGRES.start();
        KAFKA.start();
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(Topics.ALBUM_READY, 3, (short) 1),
                    new NewTopic(Topics.dlt(Topics.ALBUM_READY), 3, (short) 1))).all().get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        r.add("app.retry.max-retries", () -> "1");
        r.add("app.retry.initial-interval", () -> "PT0.1S");
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper json;

    @Autowired
    org.springframework.kafka.config.KafkaListenerEndpointRegistry listenerRegistry;

    @Test
    void listenerRetriesAfterAuthenticationFailuresInsteadOfStopping() {
        assertThat(listenerRegistry.getListenerContainers()).isNotEmpty().allSatisfy(c ->
                assertThat(c.getContainerProperties().getAuthExceptionRetryInterval())
                        .isEqualTo(java.time.Duration.ofSeconds(10)));
    }

    @Test
    void duplicateAlbumReadyEventsProduceExactlyOneNotification(CapturedOutput output) throws Exception {
        UUID album = UUID.randomUUID();
        AlbumReadyEvent e = AlbumReadyEvent.of(album, UUID.randomUUID(), 3, Instant.now());
        String value = json.writeValueAsString(e);
        for (int i = 0; i < 3; i++) { // e.g. outbox relay re-sent after a lease expired
            send(album.toString(), value);
        }

        await().atMost(Duration.ofSeconds(30)).until(() ->
                output.getOut().split("notification duplicate skipped").length - 1 >= 2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_deliveries WHERE album_id = ?", Long.class, album))
                .isEqualTo(1);
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            assertThat(admin.listConsumerGroups().all().get().stream().map(g -> g.groupId()))
                    .contains("notification-album-ready").doesNotContain("album-ready"); // spec §5 group name
        }
        long delivered = output.getOut().lines()
                .filter(l -> l.contains("NOTIFICATION delivered") && l.contains(album.toString())).count();
        assertThat(delivered).isEqualTo(1);
    }

    @Test
    void malformedRecordIsDeadLettered(CapturedOutput output) throws Exception {
        String marker = "garbage-" + UUID.randomUUID();
        send("k", marker);
        List<ConsumerRecord<String, String>> dlt = new ArrayList<>();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()))) {
            String topic = Topics.dlt(Topics.ALBUM_READY);
            List<TopicPartition> parts = c.partitionsFor(topic).stream().map(p -> new TopicPartition(topic, p.partition())).toList();
            c.assign(parts);
            c.seekToBeginning(parts);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && dlt.stream().noneMatch(r -> marker.equals(r.value()))) {
                c.poll(Duration.ofMillis(200)).forEach(dlt::add);
            }
        }
        assertThat(dlt).anyMatch(r -> marker.equals(r.value()));
        assertThat(output.getOut()).doesNotContain("NOTIFICATION delivered type=ALBUM_READY albumId=" + marker);
    }

    private static void send(String key, String value) throws Exception {
        try (KafkaProducer<String, String> p = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName()))) {
            p.send(new ProducerRecord<>(Topics.ALBUM_READY, key, value)).get(10, TimeUnit.SECONDS);
        }
    }
}
