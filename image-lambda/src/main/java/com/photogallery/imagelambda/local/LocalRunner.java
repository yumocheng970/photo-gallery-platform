package com.photogallery.imagelambda.local;

import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.serialization.PojoSerializer;
import com.amazonaws.services.lambda.runtime.serialization.events.LambdaEventSerializers;
import com.photogallery.imagelambda.handler.S3ObjectCreatedHandler;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * LOCAL invocation of the real handler class in a plain JVM. This is NOT AWS Lambda: no Lambda runtime, IAM role,
 * VPC networking, S3 trigger or async retry policy is involved. It parses a real-format S3 notification JSON with the
 * same serializer library the Lambda Java runtime uses, then calls {@code handleRequest} once.
 *
 * <p>Usage: {@code java -cp image-lambda.jar com.photogallery.imagelambda.local.LocalRunner event.json}
 * (see {@code scripts/run-image-lambda.sh}). Exit code 0 = no transient failures, 1 = Lambda would retry.
 */
public final class LocalRunner {

    private LocalRunner() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("usage: LocalRunner <s3-event.json>");
            System.exit(2);
        }
        S3Event event = parse(Path.of(args[0]));
        try {
            new S3ObjectCreatedHandler().handleRequest(event, null);
            System.err.println("LocalRunner: handler returned normally (local invocation, not AWS Lambda)");
        } catch (S3ObjectCreatedHandler.RetryableBatchFailureException e) {
            System.err.println("LocalRunner: handler threw; real Lambda would retry this event: " + e.getMessage());
            System.exit(1);
        }
    }

    public static S3Event parse(Path json) throws IOException {
        try (InputStream in = Files.newInputStream(json)) {
            return parse(in);
        }
    }

    public static S3Event parse(InputStream json) {
        PojoSerializer<S3Event> serializer =
                LambdaEventSerializers.serializerFor(S3Event.class, LocalRunner.class.getClassLoader());
        return serializer.fromJson(json);
    }
}
