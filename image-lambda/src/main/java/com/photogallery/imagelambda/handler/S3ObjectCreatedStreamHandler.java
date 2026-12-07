package com.photogallery.imagelambda.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.imagelambda.config.ImageLambdaFactory;
import com.photogallery.imagelambda.handler.S3ObjectCreatedHandler.RetryableBatchFailureException;
import com.photogallery.imagelambda.pipeline.BatchProcessor;
import com.photogallery.imagelambda.pipeline.BatchResult;
import com.photogallery.imagelambda.pipeline.S3ObjectRef;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The AWS Lambda entry point: {@code com.photogallery.imagelambda.handler.S3ObjectCreatedStreamHandler::handleRequest}.
 *
 * <p>Why a stream handler: on the real AWS Java 21 runtime, the typed {@code RequestHandler<S3Event, Void>} failed
 * before any project code ran ("An error occurred during JSON parsing", {@code ClassNotFoundException:
 * com.amazonaws.services.s3.event.S3EventNotification$S3EventNotificationRecord}): the runtime's built-in serializer
 * took an AWS SDK v1 code path for {@code S3Event}. Local runs never exercised that serializer. Reading the
 * notification JSON here with the bundled Jackson removes the dependency on the runtime's event serialization.
 * Only the three fields the pipeline uses are read: {@code eventName}, {@code s3.bucket.name}, {@code s3.object.key}.
 * The key is URL-decoded the same way as {@code S3EventNotification.S3ObjectEntity#getUrlDecodedKey()}.
 *
 * <p>Batch and retry semantics are identical to {@link S3ObjectCreatedHandler}: a transient failure of any record
 * throws, so the asynchronous invocation is retried; permanent rejections do not throw.
 */
public class S3ObjectCreatedStreamHandler implements RequestStreamHandler {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final BatchProcessor batch;

    /** Used by the Lambda runtime: one instance per execution environment, so the S3 and Kafka clients are reused. */
    public S3ObjectCreatedStreamHandler() {
        this(ImageLambdaFactory.fromEnvironment());
    }

    public S3ObjectCreatedStreamHandler(BatchProcessor batch) {
        this.batch = batch;
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        BatchResult result = batch.process(parse(input));
        if (result.needsRetry()) {
            throw new RetryableBatchFailureException(result.failedKeys());
        }
        output.write("null".getBytes(StandardCharsets.UTF_8));
    }

    static List<S3ObjectRef> parse(InputStream input) throws IOException {
        JsonNode records = MAPPER.readTree(input).path("Records");
        List<S3ObjectRef> refs = new ArrayList<>();
        for (JsonNode r : records) {
            String key = text(r.path("s3").path("object").path("key"));
            refs.add(new S3ObjectRef(text(r.path("eventName")), text(r.path("s3").path("bucket").path("name")),
                    key == null ? null : URLDecoder.decode(key, StandardCharsets.UTF_8)));
        }
        return refs;
    }

    private static String text(JsonNode n) {
        return n.isTextual() ? n.asText() : null;
    }
}
