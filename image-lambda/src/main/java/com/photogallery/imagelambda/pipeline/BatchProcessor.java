package com.photogallery.imagelambda.pipeline;

import com.photogallery.imagelambda.key.OriginalKey;
import com.photogallery.imagelambda.log.StructuredLog;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Processes EVERY record in an S3 notification, even when an earlier one fails, so one bad record never starves the
 * others. If any record failed transiently, the caller fails the whole invocation and Lambda retries the whole
 * event. Records that already succeeded are then processed again, which is safe because outputs are rewritten to the
 * same keys and the event is republished with the same stable eventId (the Phase 3 consumer deduplicates it).
 *
 * <p>S3 is not known to batch several objects into one notification today, but the event format is a list, so the
 * function must not assume a single record.
 */
public class BatchProcessor {

    private final PhotoProcessor processor;
    private final StructuredLog log;

    public BatchProcessor(PhotoProcessor processor, StructuredLog log) {
        this.processor = processor;
        this.log = log;
    }

    public BatchResult process(List<S3ObjectRef> records) {
        int processed = 0;
        int rejected = 0;
        int skipped = 0;
        List<String> failed = new ArrayList<>();

        for (S3ObjectRef record : records) {
            if (!record.isObjectCreated()) {
                skipped++;
                log.info("s3.record.skipped", Map.of("eventName", String.valueOf(record.eventName()),
                        "key", String.valueOf(record.key())));
                continue;
            }
            try {
                switch (processor.process(record.bucket(), record.key())) {
                    case PROCESSED -> processed++;
                    case REJECTED -> rejected++;
                    case SKIPPED -> skipped++;
                }
            } catch (RuntimeException e) { // transient (or an unexpected bug): retry rather than silently drop
                failed.add(record.key());
                logFailure(record, e);
            }
        }

        BatchResult result = new BatchResult(processed, rejected, skipped, failed);
        log.info("s3.batch.done", Map.of("records", records.size(), "processed", processed, "rejected", rejected,
                "skipped", skipped, "failed", failed.size()));
        return result;
    }

    private void logFailure(S3ObjectRef record, RuntimeException e) {
        Optional<OriginalKey> ids = OriginalKey.parse(record.key());
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("albumId", ids.map(OriginalKey::albumId).orElse(null));
        fields.put("photoId", ids.map(OriginalKey::photoId).orElse(null));
        fields.put("uploadId", ids.map(OriginalKey::uploadId).orElse(null));
        fields.put("bucket", record.bucket());
        fields.put("key", record.key());
        fields.put("retryable", true);
        fields.put("error", e.getClass().getName());
        fields.put("message", String.valueOf(e.getMessage()));
        log.error("photo.processing_failed", fields);
    }
}
