package com.photogallery.imagelambda.local;

import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.serialization.PojoSerializer;
import com.amazonaws.services.lambda.runtime.serialization.events.LambdaEventSerializers;
import com.photogallery.imagelambda.handler.S3ObjectCreatedHandler;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * LOCAL invocation of the real handler class in a plain JVM. This is NOT AWS Lambda: no Lambda runtime, IAM role,
 * VPC networking, S3 trigger or async retry policy is involved. It parses a real-format S3 notification JSON with the
 * same serializer library the Lambda Java runtime uses, then calls {@code handleRequest} once.
 *
 * <p>Usage:
 * <ul>
 *   <li>{@code LocalRunner <s3-event.json>}: a notification file you wrote;</li>
 *   <li>{@code LocalRunner --key <originalKey> [--bucket <bucket>]}: builds a one-record ObjectCreated:Put
 *       notification from the bundled template ({@code events/s3-object-created.template.json}); the bucket defaults
 *       to {@code S3_BUCKET}. Used by {@code scripts/run-image-lambda.sh} and the Kubernetes Job runner, so a
 *       container needs no extra files.</li>
 * </ul>
 * Exit code 0 = no transient failures, 1 = Lambda would retry, 2 = usage error.
 */
public final class LocalRunner {

    static final String TEMPLATE = "events/s3-object-created.template.json";
    // Real notifications URL-encode keys. gallery-service keys only use [0-9a-f-/], which need no encoding, so the
    // template path refuses anything that would (rather than silently producing a wrong event).
    private static final Pattern SAFE_KEY = Pattern.compile("[A-Za-z0-9/._-]+");
    private static final Pattern SAFE_BUCKET = Pattern.compile("[a-z0-9.-]+");

    private LocalRunner() {
    }

    public static void main(String[] args) throws IOException {
        S3Event event;
        try {
            event = eventFromArgs(args, System.getenv("S3_BUCKET"));
        } catch (IllegalArgumentException e) {
            System.err.println("LocalRunner: " + e.getMessage());
            System.err.println("usage: LocalRunner <s3-event.json> | --key <originalKey> [--bucket <bucket>]");
            System.exit(2);
            return;
        }
        try {
            new S3ObjectCreatedHandler().handleRequest(event, null);
            System.err.println("LocalRunner: handler returned normally (local invocation, not AWS Lambda)");
        } catch (S3ObjectCreatedHandler.RetryableBatchFailureException e) {
            System.err.println("LocalRunner: handler threw; real Lambda would retry this event: " + e.getMessage());
            System.exit(1);
        }
    }

    static S3Event eventFromArgs(String[] args, String defaultBucket) throws IOException {
        if (args.length == 1 && !args[0].startsWith("--")) {
            return parse(Path.of(args[0]));
        }
        String key = null;
        String bucket = defaultBucket;
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value for " + flag);
            }
            String value = args[++i];
            switch (flag) {
                case "--key" -> key = value;
                case "--bucket" -> bucket = value;
                default -> throw new IllegalArgumentException("unknown argument " + flag);
            }
        }
        if (key == null) {
            throw new IllegalArgumentException("an event file or --key is required");
        }
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("--bucket or S3_BUCKET is required");
        }
        return parse(new ByteArrayInputStream(fromTemplate(bucket, key).getBytes(StandardCharsets.UTF_8)));
    }

    static String fromTemplate(String bucket, String key) {
        if (!SAFE_KEY.matcher(key).matches() || !SAFE_BUCKET.matcher(bucket).matches()) {
            throw new IllegalArgumentException(
                    "key or bucket contains characters the template path does not URL-encode: " + key + " / " + bucket);
        }
        try (InputStream in = LocalRunner.class.getClassLoader().getResourceAsStream(TEMPLATE)) {
            if (in == null) {
                throw new IllegalStateException("missing classpath resource " + TEMPLATE);
            }
            String template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return template.replace("__BUCKET__", bucket).replace("__KEY__", key);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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
