package com.photogallery.imagelambda.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.photogallery.imagelambda.config.ImageLambdaFactory;
import com.photogallery.imagelambda.pipeline.BatchProcessor;
import com.photogallery.imagelambda.pipeline.BatchResult;
import com.photogallery.imagelambda.pipeline.S3ObjectRef;
import java.util.List;

/**
 * Lambda entry point: {@code com.photogallery.imagelambda.handler.S3ObjectCreatedHandler::handleRequest}.
 * Intended trigger: S3 ObjectCreated, filtered to prefix {@code originals/} (configured on the bucket in Phase 7-lite).
 *
 * <p>Thin on purpose: map the event, process every record, and if any record failed transiently, throw so the
 * asynchronous invocation is retried. Permanent rejections do not throw.
 */
public class S3ObjectCreatedHandler implements RequestHandler<S3Event, Void> {

    static {
        System.setProperty("java.awt.headless", "true"); // no display on Lambda; must be set before any AWT use
    }

    private final BatchProcessor batch;

    /** Used by the Lambda runtime: one instance per execution environment, so the S3 client is reused. */
    public S3ObjectCreatedHandler() {
        this(ImageLambdaFactory.fromEnvironment());
    }

    public S3ObjectCreatedHandler(BatchProcessor batch) {
        this.batch = batch;
    }

    @Override
    public Void handleRequest(S3Event event, Context context) {
        BatchResult result = batch.process(toRefs(event));
        if (result.needsRetry()) {
            throw new RetryableBatchFailureException(result.failedKeys());
        }
        return null;
    }

    static List<S3ObjectRef> toRefs(S3Event event) {
        if (event == null || event.getRecords() == null) {
            return List.of();
        }
        return event.getRecords().stream().map(S3ObjectCreatedHandler::toRef).toList();
    }

    private static S3ObjectRef toRef(S3EventNotificationRecord r) {
        String bucket = r.getS3() == null || r.getS3().getBucket() == null ? null : r.getS3().getBucket().getName();
        // getUrlDecodedKey: S3 URL-encodes keys in notifications ('+' for space, %XX escapes).
        String key = r.getS3() == null || r.getS3().getObject() == null ? null : r.getS3().getObject().getUrlDecodedKey();
        return new S3ObjectRef(r.getEventName(), bucket, key);
    }

    /** Thrown to make Lambda retry the invocation; message lists only object keys (no secrets, no image data). */
    public static class RetryableBatchFailureException extends RuntimeException {

        private final List<String> failedKeys;

        public RetryableBatchFailureException(List<String> failedKeys) {
            super(failedKeys.size() + " record(s) failed transiently and need a retry: " + failedKeys);
            this.failedKeys = List.copyOf(failedKeys);
        }

        public List<String> failedKeys() {
            return failedKeys;
        }
    }
}
