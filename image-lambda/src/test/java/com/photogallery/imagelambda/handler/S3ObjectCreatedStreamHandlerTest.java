package com.photogallery.imagelambda.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.photogallery.imagelambda.config.ImageLambdaFactory;
import com.photogallery.imagelambda.config.LambdaConfig;
import com.photogallery.imagelambda.log.StructuredLog;
import com.photogallery.imagelambda.pipeline.S3ObjectRef;
import com.photogallery.imagelambda.support.InMemoryObjectStorage;
import com.photogallery.imagelambda.support.RecordingPublisher;
import com.photogallery.imagelambda.support.S3Events;
import com.photogallery.imagelambda.support.TestImages;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The stream entry point used on AWS must map events exactly like the typed handler and process them the same way. */
class S3ObjectCreatedStreamHandlerTest {

    private static InputStream json(List<S3Events.Rec> recs) {
        return new ByteArrayInputStream(S3Events.json(recs).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void parsesRealFormatNotificationsLikeTheTypedHandler_includingUrlEncodedKeys() throws Exception {
        List<S3Events.Rec> recs = List.of(
                S3Events.createdRecord("b1", "originals/a/p/u/source"),
                S3Events.createdRecord("b1", "originals/with space+plus/ü/x/source"),
                new S3Events.Rec("ObjectRemoved:Delete", "b2", "originals/a/b/c/source"));

        List<S3ObjectRef> fromStream = S3ObjectCreatedStreamHandler.parse(json(recs));
        List<S3ObjectRef> fromTyped = S3ObjectCreatedHandler.toRefs(S3Events.event(recs.toArray(S3Events.Rec[]::new)));

        assertThat(fromStream).isEqualTo(fromTyped);
        assertThat(fromStream.get(1).key()).isEqualTo("originals/with space+plus/ü/x/source");
        assertThat(fromStream.get(2).isObjectCreated()).isFalse();
    }

    @Test
    void missingFieldsBecomeNullsAndEmptyEventsGiveNoRecords() throws Exception {
        String partial = "{\"Records\":[{\"eventName\":\"ObjectCreated:Put\",\"s3\":{\"bucket\":{}}}]}";
        assertThat(S3ObjectCreatedStreamHandler.parse(new ByteArrayInputStream(partial.getBytes(StandardCharsets.UTF_8))))
                .containsExactly(new S3ObjectRef("ObjectCreated:Put", null, null));
        assertThat(S3ObjectCreatedStreamHandler.parse(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8))))
                .isEmpty();
    }

    @Test
    void processesARealImageEndToEndAndPublishesPhotoProcessed() throws Exception {
        List<String> ops = new ArrayList<>();
        InMemoryObjectStorage storage = new InMemoryObjectStorage(ops);
        RecordingPublisher publisher = new RecordingPublisher(ops);
        S3ObjectCreatedStreamHandler handler = new S3ObjectCreatedStreamHandler(ImageLambdaFactory.build(
                LambdaConfig.fromEnv(Map.of("S3_BUCKET", "bucket")), storage, publisher,
                new StructuredLog(line -> { }, Clock.systemUTC()), Clock.systemUTC()));
        String key = S3Events.originalKey(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        storage.putOriginal(key, TestImages.jpeg(800, 600));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        handler.handleRequest(json(List.of(S3Events.createdRecord("bucket", key))), out, null);

        assertThat(publisher.published()).hasSize(1);
        assertThat(publisher.rejected()).isEmpty();
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("null");
    }
}
