package com.photogallery.gallery.events;

import com.photogallery.events.Topics;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Thin Kafka adapter. Parse, then apply in one DB transaction. If either throws, the error handler retries or
 * dead-letters the record (see KafkaConfig); the offset is committed only after a normal return, i.e. after the DB
 * commit, or after the record was successfully written to its DLT.
 */
@Component
public class PhotoEventListener {

    private final PhotoEventParser parser;
    private final PhotoEventService service;

    public PhotoEventListener(PhotoEventParser parser, PhotoEventService service) {
        this.parser = parser;
        this.service = service;
    }

    @KafkaListener(id = "photo-processed", topics = Topics.PHOTO_PROCESSED, groupId = "${app.kafka.photo-group-id}")
    public void onProcessed(ConsumerRecord<String, String> record) {
        service.applyProcessed(parser.processed(record.value()), ref(record));
    }

    @KafkaListener(id = "photo-rejected", topics = Topics.PHOTO_REJECTED, groupId = "${app.kafka.photo-group-id}")
    public void onRejected(ConsumerRecord<String, String> record) {
        service.applyRejected(parser.rejected(record.value()), ref(record));
    }

    private static RecordRef ref(ConsumerRecord<?, ?> r) {
        return new RecordRef(r.topic(), r.partition(), r.offset());
    }
}
