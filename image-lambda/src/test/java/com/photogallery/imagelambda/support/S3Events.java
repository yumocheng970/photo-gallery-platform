package com.photogallery.imagelambda.support;

import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.photogallery.imagelambda.local.LocalRunner;
import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Builds S3 notification JSON in the real wire format (as documented by AWS and shown in
 * {@code src/main/resources/events/s3-object-created.template.json}) and parses it with the Lambda runtime's serializer,
 * exactly as the runtime would before calling the handler. Keys are URL-encoded like real notifications.
 */
public final class S3Events {

    private S3Events() {
    }

    public record Rec(String eventName, String bucket, String key) {
    }

    public static Rec createdRecord(String bucket, String key) {
        return new Rec("ObjectCreated:Put", bucket, key);
    }

    public static S3Event event(Rec... records) {
        return LocalRunner.parse(new ByteArrayInputStream(json(List.of(records)).getBytes(StandardCharsets.UTF_8)));
    }

    public static S3Event created(String bucket, String... keys) {
        return event(java.util.Arrays.stream(keys).map(k -> createdRecord(bucket, k)).toArray(Rec[]::new));
    }

    public static String json(List<Rec> records) {
        return records.stream().map(S3Events::record).collect(Collectors.joining(",", "{\"Records\":[", "]}"));
    }

    private static String record(Rec r) {
        String encodedKey = URLEncoder.encode(r.key(), StandardCharsets.UTF_8).replace("%2F", "/");
        return """
                {
                  "eventVersion": "2.1",
                  "eventSource": "aws:s3",
                  "awsRegion": "us-east-1",
                  "eventTime": "2026-11-25T10:00:00.000Z",
                  "eventName": "%s",
                  "userIdentity": {"principalId": "AWS:EXAMPLE"},
                  "requestParameters": {"sourceIPAddress": "127.0.0.1"},
                  "responseElements": {"x-amz-request-id": "EXAMPLE", "x-amz-id-2": "EXAMPLE"},
                  "s3": {
                    "s3SchemaVersion": "1.0",
                    "configurationId": "originals-to-image-lambda",
                    "bucket": {"name": "%s", "ownerIdentity": {"principalId": "EXAMPLE"}, "arn": "arn:aws:s3:::%s"},
                    "object": {"key": "%s", "size": 1024, "eTag": "0123456789abcdef", "sequencer": "%s"}
                  }
                }""".formatted(r.eventName(), r.bucket(), r.bucket(), encodedKey,
                UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase());
    }

    public static String originalKey(UUID album, UUID photo, UUID upload) {
        return "originals/" + album + "/" + photo + "/" + upload + "/source";
    }
}
