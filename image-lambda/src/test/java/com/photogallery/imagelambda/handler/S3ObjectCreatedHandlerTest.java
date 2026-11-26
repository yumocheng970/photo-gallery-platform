package com.photogallery.imagelambda.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.photogallery.events.EventIds;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.imagelambda.config.ImageLambdaFactory;
import com.photogallery.imagelambda.config.LambdaConfig;
import com.photogallery.imagelambda.handler.S3ObjectCreatedHandler.RetryableBatchFailureException;
import com.photogallery.imagelambda.key.OriginalKey;
import com.photogallery.imagelambda.key.ProcessedKeys;
import com.photogallery.imagelambda.log.StructuredLog;
import com.photogallery.imagelambda.pipeline.S3ObjectRef;
import com.photogallery.imagelambda.support.InMemoryObjectStorage;
import com.photogallery.imagelambda.support.RecordingPublisher;
import com.photogallery.imagelambda.support.S3Events;
import com.photogallery.imagelambda.support.TestImages;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Batch semantics through the real handler, with events parsed from real-format S3 notification JSON by the Lambda
 * runtime's own serializer. "Retry" = invoking the handler again with the same event, which is what Lambda's async
 * retry does.
 */
class S3ObjectCreatedHandlerTest {

    private static final String BUCKET = "photo-gallery-test";

    private final List<String> ops = new ArrayList<>();
    private final List<String> logLines = new ArrayList<>();
    private final InMemoryObjectStorage storage = new InMemoryObjectStorage(ops);
    private final RecordingPublisher publisher = new RecordingPublisher(ops);
    private final S3ObjectCreatedHandler handler = new S3ObjectCreatedHandler(ImageLambdaFactory.build(
            LambdaConfig.fromEnv(Map.of("S3_BUCKET", BUCKET)), storage, publisher,
            new StructuredLog(logLines::add, Clock.systemUTC()), Clock.systemUTC()));

    private final UUID album = UUID.randomUUID();

    private record Photo(UUID id, UUID upload, String key, ProcessedKeys out) {
    }

    private Photo uploaded(int w, int h) {
        UUID id = UUID.randomUUID();
        UUID upload = UUID.randomUUID();
        String key = S3Events.originalKey(album, id, upload);
        storage.putOriginal(key, TestImages.jpeg(w, h));
        return new Photo(id, upload, key, ProcessedKeys.of(new OriginalKey(album, id, upload)));
    }

    @Test
    void middleRecordFailsTransiently_othersStillProcessed_thenRetryCompletesEverything() {
        Photo p1 = uploaded(800, 600);
        Photo p2 = uploaded(800, 600);
        Photo p3 = uploaded(800, 600);
        storage.failPuts(p2.out().watermarkedKey(), 1); // e.g. S3 503 on p2's second write
        S3Event event = S3Events.created(BUCKET, p1.key(), p2.key(), p3.key());

        // Attempt 1: every record is attempted; the invocation fails because p2 failed.
        assertThatThrownBy(() -> handler.handleRequest(event, null))
                .isInstanceOf(RetryableBatchFailureException.class)
                .satisfies(e -> assertThat(((RetryableBatchFailureException) e).failedKeys()).containsExactly(p2.key()));
        assertThat(publishedPhotoIds()).containsExactly(p1.id(), p3.id());
        // p2's first write landed but no event exists for it: never "event without both objects".
        assertThat(storage.get(p2.out().previewKey())).isPresent();
        assertThat(storage.get(p2.out().watermarkedKey())).isEmpty();

        // Attempt 2 (Lambda retry of the same event): succeeds.
        assertThatCode(() -> handler.handleRequest(event, null)).doesNotThrowAnyException();

        // p1 and p3 were republished with the SAME eventIds (consumer dedupes); p2 is published once.
        assertThat(publishedPhotoIds()).containsExactly(p1.id(), p3.id(), p1.id(), p2.id(), p3.id());
        assertThat(eventIdsFor(p1)).hasSize(2).containsOnly(EventIds.stable(p1.id(), p1.upload(), "photo.processed"));
        assertThat(eventIdsFor(p3)).hasSize(2).containsOnly(EventIds.stable(p3.id(), p3.upload(), "photo.processed"));
        // Still exactly 3 originals + 6 processed objects: retries overwrite, never multiply.
        assertThat(storage.objects()).hasSize(9);
    }

    @Test
    void publishFailureForOneRecordFailsTheInvocationButNotTheOtherRecords() {
        Photo p1 = uploaded(400, 300);
        Photo p2 = uploaded(400, 300);
        publisher.failPublishes(p1.id(), 1); // e.g. broker unavailable for that send
        S3Event event = S3Events.created(BUCKET, p1.key(), p2.key());

        assertThatThrownBy(() -> handler.handleRequest(event, null)).isInstanceOf(RetryableBatchFailureException.class);
        assertThat(publishedPhotoIds()).containsExactly(p2.id());

        handler.handleRequest(event, null);
        assertThat(publishedPhotoIds()).containsExactly(p2.id(), p1.id(), p2.id());
    }

    @Test
    void persistentFailureKeepsFailingEveryAttemptAndNeverPublishes() {
        // Lambda async default: 1 attempt + 2 retries, then the on-failure destination (configured in Phase 7-lite).
        Photo p = uploaded(400, 300);
        storage.failPuts(p.out().previewKey(), 3);
        S3Event event = S3Events.created(BUCKET, p.key());

        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThatThrownBy(() -> handler.handleRequest(event, null)).isInstanceOf(RetryableBatchFailureException.class);
        }
        assertThat(publisher.published()).isEmpty();
    }

    @Test
    void permanentRejectionInABatchDoesNotFailTheInvocation() {
        Photo good = uploaded(400, 300);
        UUID badPhoto = UUID.randomUUID();
        String badKey = S3Events.originalKey(album, badPhoto, UUID.randomUUID());
        storage.putOriginal(badKey, "definitely not an image".getBytes());

        assertThatCode(() -> handler.handleRequest(S3Events.created(BUCKET, badKey, good.key()), null))
                .doesNotThrowAnyException();

        assertThat(publishedPhotoIds()).containsExactly(good.id());
        assertThat(logLines).anySatisfy(l -> assertThat(l)
                .contains("\"event\":\"photo.rejected\"")
                .contains("\"photoId\":\"" + badPhoto + "\"")
                .contains("\"reason\":\"UNSUPPORTED_FORMAT\""));
    }

    @Test
    void mixedBatchRetriesOnlyBecauseOfTheTransientRecord() {
        Photo transientFail = uploaded(400, 300);
        String bad = S3Events.originalKey(album, UUID.randomUUID(), UUID.randomUUID());
        storage.putOriginal(bad, new byte[] {1, 2, 3});
        storage.failPuts(transientFail.out().previewKey(), 1);

        assertThatThrownBy(() -> handler.handleRequest(S3Events.created(BUCKET, bad, transientFail.key()), null))
                .satisfies(e -> assertThat(((RetryableBatchFailureException) e).failedKeys())
                        .containsExactly(transientFail.key()));
    }

    @Test
    void nonCreateEventsAreSkipped() {
        Photo p = uploaded(400, 300);
        S3Event event = S3Events.event(new S3Events.Rec("ObjectRemoved:Delete", BUCKET, p.key()));

        handler.handleRequest(event, null);

        assertThat(ops).isEmpty();
        assertThat(publisher.published()).isEmpty();
    }

    @Test
    void emptyOrNullEventIsANoOp() {
        assertThatCode(() -> handler.handleRequest(new S3Event(List.of()), null)).doesNotThrowAnyException();
        assertThatCode(() -> handler.handleRequest(null, null)).doesNotThrowAnyException();
    }

    @Test
    void keysAreUrlDecodedFromTheNotification() {
        // S3 notifications encode spaces as '+' and other characters as %XX.
        S3Event event = S3Events.event(S3Events.createdRecord(BUCKET, "originals/a b=c/source"));
        assertThat(S3Events.json(List.of(S3Events.createdRecord(BUCKET, "originals/a b=c/source"))))
                .contains("originals/a+b%3Dc/source");
        assertThat(S3ObjectCreatedHandler.toRefs(event))
                .containsExactly(new S3ObjectRef("ObjectCreated:Put", BUCKET, "originals/a b=c/source"));
    }

    private List<UUID> publishedPhotoIds() {
        return publisher.published().stream().map(PhotoProcessedEvent::photoId).toList();
    }

    private List<UUID> eventIdsFor(Photo p) {
        return publisher.published().stream().filter(e -> e.photoId().equals(p.id())).map(PhotoProcessedEvent::eventId).toList();
    }
}
