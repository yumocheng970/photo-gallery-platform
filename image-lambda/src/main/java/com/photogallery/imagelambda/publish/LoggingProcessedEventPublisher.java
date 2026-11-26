package com.photogallery.imagelambda.publish;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.imagelambda.log.StructuredLog;
import java.util.Map;

/**
 * PHASE 2 PLACEHOLDER. Writes the event that WOULD be published as a log line and sends it nowhere. It is not a
 * Kafka integration and proves nothing about delivery; the real {@code KafkaProcessedEventPublisher} arrives in
 * Phase 3. The log line says so explicitly so evidence can never be mistaken for a Kafka send.
 */
public class LoggingProcessedEventPublisher implements ProcessedEventPublisher {

    private final StructuredLog log;

    public LoggingProcessedEventPublisher(StructuredLog log) {
        this.log = log;
    }

    @Override
    public void publish(PhotoProcessedEvent event) {
        log.info("photo.processed.placeholder_publish", Map.of(
                "transport", "NONE: Phase 2 logging placeholder, not sent to Kafka",
                "payload", event));
    }
}
