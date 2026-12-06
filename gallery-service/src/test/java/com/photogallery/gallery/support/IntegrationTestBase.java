package com.photogallery.gallery.support;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.gallery.storage.S3KeyFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import com.photogallery.events.Topics;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.kafka.KafkaContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Real PostgreSQL 16.16 and LocalStack 4.14.0 (S3 with SigV4 signature validation ON), started once per JVM
 * and shared by all integration tests. Each test starts from empty tables.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class IntegrationTestBase {

    public static final String BUCKET = "gallery-test";
    public static final String PASSWORD = "test-password-123";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16.16"));

    /** Same broker image as compose; auto topic creation OFF, as in every real environment of this project. */
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.2"))
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    public static final List<String> TOPICS = List.of(
            Topics.PHOTO_PROCESSED, Topics.PHOTO_REJECTED, Topics.ALBUM_READY,
            Topics.dlt(Topics.PHOTO_PROCESSED), Topics.dlt(Topics.PHOTO_REJECTED));

    static final LocalStackContainer LOCALSTACK = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"))
            .withServices(LocalStackContainer.Service.S3)
            .withEnv("S3_SKIP_SIGNATURE_VALIDATION", "0");

    private static final String JWT_SECRET;

    static {
        POSTGRES.start();
        LOCALSTACK.start();
        KAFKA.start();
        try (Admin admin = admin()) {
            admin.createTopics(TOPICS.stream().map(t -> new NewTopic(t, 3, (short) 1)).toList()).all().get();
        } catch (Exception e) {
            throw new IllegalStateException("topic creation failed", e);
        }
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        JWT_SECRET = Base64.getEncoder().encodeToString(key);
        try (S3Client s3 = adminS3()) {
            s3.createBucket(b -> b.bucket(BUCKET));
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("app.jwt.secret", () -> JWT_SECRET);
        r.add("app.s3.bucket", () -> BUCKET);
        r.add("app.s3.region", LOCALSTACK::getRegion);
        r.add("app.s3.endpoint", () -> LOCALSTACK.getEndpoint().toString());
        r.add("app.s3.path-style", () -> "true");
        r.add("app.s3.access-key", LOCALSTACK::getAccessKey);
        r.add("app.s3.secret-key", LOCALSTACK::getSecretKey);
        r.add("app.upload.max-size-bytes", () -> "1048576");
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        // Fast, still bounded, retries so retry/DLT tests finish quickly.
        r.add("app.kafka.retry.max-retries", () -> "2");
        r.add("app.kafka.retry.initial-interval", () -> "PT0.1S");
        r.add("app.kafka.retry.max-interval", () -> "PT0.5S");
        r.add("app.kafka.retry.dlt-send-timeout", () -> "PT3S");
        r.add("spring.kafka.producer.properties.max.block.ms", () -> "2000");
        r.add("app.outbox.poll-interval", () -> "PT0.2S");
        r.add("app.outbox.lease", () -> "PT2S");
    }

    public static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
    }

    protected static S3Client adminS3() {
        return S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .forcePathStyle(true)
                .build();
    }

    protected static final HttpClient HTTP = HttpClient.newHttpClient();

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected ObjectMapper json;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected PasswordEncoder passwordEncoder;

    private String cachedHash;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE processed_events, outbox_events, album_access, photos, albums, users CASCADE");
    }

    // ---------- users & auth ----------

    protected UUID createUser(String username, String role) {
        if (cachedHash == null) {
            cachedHash = passwordEncoder.encode(PASSWORD);
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, ?, ?)", id, username, cachedHash, role);
        return id;
    }

    protected String login(String username) throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("username", username, "password", PASSWORD))))
                .andReturn();
        if (r.getResponse().getStatus() != 200) {
            throw new IllegalStateException("login failed: " + r.getResponse().getContentAsString());
        }
        return body(r).get("accessToken").asText();
    }

    /** Creates a user and returns a bearer token for it. */
    protected String userToken(String username, String role) throws Exception {
        createUser(username, role);
        return login(username);
    }

    // ---------- request helpers ----------

    protected static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder req, String token) {
        return req.header("Authorization", "Bearer " + token);
    }

    protected MockHttpServletRequestBuilder jsonBody(MockHttpServletRequestBuilder req, Object body) throws Exception {
        return req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    protected JsonNode body(MvcResult r) throws Exception {
        return json.readTree(r.getResponse().getContentAsString());
    }

    protected UUID createAlbum(String token, String title) throws Exception {
        MvcResult r = mvc.perform(jsonBody(auth(post("/api/albums"), token), Map.of("title", title))).andReturn();
        if (r.getResponse().getStatus() != 201) {
            throw new IllegalStateException("create album failed: " + r.getResponse().getContentAsString());
        }
        return UUID.fromString(body(r).get("id").asText());
    }

    protected MvcResult requestUploadRaw(String token, UUID albumId, String contentType, long size) throws Exception {
        return mvc.perform(jsonBody(auth(post("/api/albums/{id}/photos/uploads", albumId), token),
                        Map.of("filename", "photo.jpg", "contentType", contentType, "sizeBytes", size)))
                .andReturn();
    }

    /** Requests a presigned upload for {@code bytes.length} JPEG bytes and returns the response JSON. */
    protected JsonNode requestUpload(String token, UUID albumId, byte[] bytes) throws Exception {
        MvcResult r = requestUploadRaw(token, albumId, "image/jpeg", bytes.length);
        if (r.getResponse().getStatus() != 201) {
            throw new IllegalStateException("upload request failed: " + r.getResponse().getContentAsString());
        }
        return body(r);
    }

    /** Requests an upload and PUTs the bytes to S3. Returns the photoId. */
    protected UUID uploadPhoto(String token, UUID albumId, byte[] bytes) throws Exception {
        JsonNode upload = requestUpload(token, albumId, bytes);
        int status = putToPresignedUrl(upload.get("upload"), bytes, null);
        if (status != 200) {
            throw new IllegalStateException("presigned PUT failed with " + status);
        }
        return UUID.fromString(upload.get("photoId").asText());
    }

    /**
     * Performs the browser's direct-to-S3 PUT, sending every signed header except those the HTTP client
     * sets itself (Content-Length). {@code skipHeader} lets a test drop one signed header on purpose.
     */
    protected static int putToPresignedUrl(JsonNode upload, byte[] bytes, String skipHeader) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(upload.get("url").asText()))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        Iterator<Map.Entry<String, JsonNode>> headers = upload.get("headers").fields();
        while (headers.hasNext()) {
            Map.Entry<String, JsonNode> h = headers.next();
            if (h.getKey().equalsIgnoreCase("content-length") || h.getKey().equalsIgnoreCase(skipHeader)) {
                continue;
            }
            req.header(h.getKey(), h.getValue().asText());
        }
        return HTTP.send(req.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    protected static byte[] fakeJpeg(int size) {
        byte[] b = new byte[size];
        new SecureRandom().nextBytes(b);
        return b;
    }

    // ---------- Kafka helpers ----------

    /** The photo.processed event image-lambda would publish for this photo row. */
    protected PhotoProcessedEvent processedEventFor(UUID photoId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT album_id, upload_id FROM photos WHERE id = ?", photoId);
        UUID albumId = (UUID) row.get("album_id");
        UUID uploadId = (UUID) row.get("upload_id");
        return PhotoProcessedEvent.of(albumId, photoId, uploadId, S3KeyFactory.originalKey(albumId, photoId, uploadId),
                S3KeyFactory.previewKey(albumId, photoId, uploadId), S3KeyFactory.watermarkedKey(albumId, photoId, uploadId),
                Instant.now());
    }

    protected PhotoRejectedEvent rejectedEventFor(UUID photoId, String reason) {
        Map<String, Object> row = jdbc.queryForMap("SELECT album_id, upload_id FROM photos WHERE id = ?", photoId);
        UUID albumId = (UUID) row.get("album_id");
        UUID uploadId = (UUID) row.get("upload_id");
        return PhotoRejectedEvent.of(albumId, photoId, uploadId, S3KeyFactory.originalKey(albumId, photoId, uploadId),
                reason, "test rejection", Instant.now());
    }

    /** Sends like image-lambda does: key = albumId, JSON value, waits for the broker ack. */
    protected RecordMetadata send(String topic, String key, String value) throws Exception {
        try (KafkaProducer<String, String> p = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName()))) {
            return p.send(new ProducerRecord<>(topic, key, value)).get(10, TimeUnit.SECONDS);
        }
    }

    protected RecordMetadata sendEvent(String topic, UUID albumId, Object event) throws Exception {
        return send(topic, albumId.toString(), json.writeValueAsString(event));
    }

    /** Reads every record of a topic from the beginning until {@code until} matches or the timeout passes. */
    protected static List<ConsumerRecord<String, String>> readTopic(String topic, Duration timeout,
                                                                    Predicate<List<ConsumerRecord<String, String>>> until) {
        List<ConsumerRecord<String, String>> out = new ArrayList<>();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()))) {
            List<TopicPartition> parts = c.partitionsFor(topic).stream()
                    .map(pi -> new TopicPartition(topic, pi.partition())).toList();
            c.assign(parts);
            c.seekToBeginning(parts);
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline && !until.test(out)) {
                c.poll(Duration.ofMillis(200)).forEach(out::add);
            }
        }
        return out;
    }

    /** Committed offset of the photo consumer group for one partition (-1 if none). */
    protected long committedOffset(String topic, int partition) throws Exception {
        try (Admin admin = admin()) {
            OffsetAndMetadata m = admin.listConsumerGroupOffsets("gallery-photo-status")
                    .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS)
                    .get(new TopicPartition(topic, partition));
            return m == null ? -1 : m.offset();
        }
    }

    protected long processedEventRows() {
        return jdbc.queryForObject("SELECT count(*) FROM processed_events", Long.class);
    }

    protected long outboxRows(UUID albumId) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE album_id = ?", Long.class, albumId);
    }

    // ---------- direct state manipulation (for read-side tests that do not need the event path) ----------

    /** Sets PROCESSED directly in SQL; event-driven tests use processedEventFor + Kafka instead. */
    protected void markProcessed(UUID photoId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT album_id, upload_id FROM photos WHERE id = ?", photoId);
        UUID albumId = (UUID) row.get("album_id");
        UUID uploadId = (UUID) row.get("upload_id");
        jdbc.update("UPDATE photos SET status = 'PROCESSED', processed_at = now(), preview_key = ?, watermarked_key = ? WHERE id = ?",
                S3KeyFactory.previewKey(albumId, photoId, uploadId),
                S3KeyFactory.watermarkedKey(albumId, photoId, uploadId),
                photoId);
    }

    protected void markAlbumReady(UUID albumId) {
        jdbc.update("UPDATE albums SET status = 'READY', expected_photo_count = "
                + "(SELECT count(*) FROM photos WHERE album_id = ?), finalized_at = now() WHERE id = ?", albumId, albumId);
    }

    protected String albumStatus(UUID albumId) {
        return jdbc.queryForObject("SELECT status FROM albums WHERE id = ?", String.class, albumId);
    }

    protected String photoStatus(UUID photoId) {
        return jdbc.queryForObject("SELECT status FROM photos WHERE id = ?", String.class, photoId);
    }

    protected long photoCount(UUID albumId) {
        return jdbc.queryForObject("SELECT count(*) FROM photos WHERE album_id = ?", Long.class, albumId);
    }
}
