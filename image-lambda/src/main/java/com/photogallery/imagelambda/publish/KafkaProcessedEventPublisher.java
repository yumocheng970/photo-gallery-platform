package com.photogallery.imagelambda.publish;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import com.photogallery.events.Topics;
import com.photogallery.imagelambda.log.StructuredLog;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Kafka transport. Key = {@code albumId} (all events of one album share a partition, preserving their append order),
 * value = event JSON. Each publish blocks until the broker acknowledges ({@code acks=all}, idempotent producer,
 * bounded {@code delivery.timeout.ms}), so the Lambda never reports success for an unacknowledged event.
 *
 * <p>Producer idempotence removes duplicates caused by this producer's own internal retries. A whole Lambda retry is
 * a new send of the same stable eventId, which gallery-service deduplicates.
 */
public class KafkaProcessedEventPublisher implements ProcessedEventPublisher, AutoCloseable {

    private final Producer<String, String> producer;
    private final Duration sendTimeout;
    private final StructuredLog log;

    public KafkaProcessedEventPublisher(Producer<String, String> producer, Duration sendTimeout, StructuredLog log) {
        this.producer = producer;
        this.sendTimeout = sendTimeout;
        this.log = log;
    }

    public static KafkaProcessedEventPublisher create(String bootstrapServers, Duration sendTimeout, StructuredLog log) {
        return create(bootstrapServers, KafkaSecurity.PLAINTEXT, sendTimeout, log);
    }

    public static KafkaProcessedEventPublisher create(String bootstrapServers, KafkaSecurity security,
                                                      Duration sendTimeout, StructuredLog log) {
        return new KafkaProcessedEventPublisher(
                new KafkaProducer<>(producerConfig(bootstrapServers, security, sendTimeout)), sendTimeout, log);
    }

    static Properties producerConfig(String bootstrapServers, Duration sendTimeout) {
        return producerConfig(bootstrapServers, KafkaSecurity.PLAINTEXT, sendTimeout);
    }

    static Properties producerConfig(String bootstrapServers, KafkaSecurity security, Duration sendTimeout) {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        p.put(ProducerConfig.CLIENT_ID_CONFIG, "image-lambda");
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "10000");
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, String.valueOf(Math.max(sendTimeout.toMillis(), 10_000)));
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "10000");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "0");
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        security.applyTo(p);
        return p;
    }

    @Override
    public void publish(PhotoProcessedEvent event) {
        send(Topics.PHOTO_PROCESSED, event.albumId(), event.eventId(), event);
    }

    @Override
    public void publish(PhotoRejectedEvent event) {
        send(Topics.PHOTO_REJECTED, event.albumId(), event.eventId(), event);
    }

    private void send(String topic, UUID albumId, UUID eventId, Object event) {
        String json;
        try {
            json = StructuredLog.JSON.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize " + topic + " event " + eventId, e);
        }
        try {
            RecordMetadata md = producer.send(new ProducerRecord<>(topic, albumId.toString(), json))
                    .get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
            log.info("kafka.published", Map.of("topic", topic, "eventId", eventId, "partition", md.partition(),
                    "offset", md.offset()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EventPublishException(topic, eventId, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new EventPublishException(topic, eventId, e instanceof ExecutionException ? e.getCause() : e);
        }
    }

    @Override
    public void close() {
        producer.close(Duration.ofSeconds(5));
    }

    /** No broker ack: transient by definition, so the record fails and Lambda retries the event. */
    public static class EventPublishException extends RuntimeException {
        public EventPublishException(String topic, UUID eventId, Throwable cause) {
            super("No broker ack for " + topic + " event " + eventId + ": " + cause, cause);
        }
    }
}
