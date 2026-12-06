package com.photogallery.gallery.config;

import com.photogallery.events.Topics;
import com.photogallery.gallery.events.InvalidEventException;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

/**
 * Consumer failure handling (Spring Boot wires this single error handler into every listener container).
 * <ul>
 *   <li>Retryable errors (DB unavailable, lock timeout, anything unclassified): bounded exponential backoff, then
 *       the dead-letter topic. Retries are blocking, which keeps per-album order within a partition.</li>
 *   <li>{@link InvalidEventException} (malformed / wrong version / contradicting keys): no retries, straight to DLT.</li>
 *   <li>A record's offset is committed as "recovered" ONLY if the DLT send was acknowledged. If the DLT send fails,
 *       the recoverer throws, the record is re-seeked and the whole retry cycle starts again; nothing is skipped.</li>
 * </ul>
 * DLT = {@code <topic>.DLT}, same partition number. Spring adds original topic/partition/offset and the exception
 * class/message as {@code kafka_dlt-*} headers.
 */
@Configuration
public class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> template, AppProperties props) {
        AppProperties.Kafka.Retry retry = props.kafka().retry();
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, ex) -> new TopicPartition(Topics.dlt(record.topic()), record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        recoverer.setWaitForSendResultTimeout(retry.dltSendTimeout());

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(retry.maxRetries());
        backOff.setInitialInterval(retry.initialInterval().toMillis());
        backOff.setMultiplier(retry.multiplier());
        backOff.setMaxInterval(retry.maxInterval().toMillis());

        DefaultErrorHandler handler = new DefaultErrorHandler((record, ex) -> {
            log.error("Dead-lettering record topic={} partition={} offset={} cause={}",
                    record.topic(), record.partition(), record.offset(), rootMessage(ex));
            recoverer.accept(record, ex); // throws if the DLT send fails -> record is retried, not skipped
        }, backOff);
        handler.addNotRetryableExceptions(InvalidEventException.class);
        handler.setCommitRecovered(true);
        return handler;
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }
}
