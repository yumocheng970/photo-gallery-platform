package com.photogallery.imagelambda.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.photogallery.events.EventIds;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.imagelambda.image.ImageDecoder;
import com.photogallery.imagelambda.image.ImageLimits;
import com.photogallery.imagelambda.image.ImageRenderer;
import com.photogallery.imagelambda.image.Watermark;
import com.photogallery.imagelambda.key.OriginalKey;
import com.photogallery.imagelambda.key.ProcessedKeys;
import com.photogallery.imagelambda.log.StructuredLog;
import com.photogallery.imagelambda.support.InMemoryObjectStorage;
import com.photogallery.imagelambda.support.RecordingPublisher;
import com.photogallery.imagelambda.support.S3Events;
import com.photogallery.imagelambda.support.TestImages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PhotoProcessorTest {

    static final String BUCKET = "photo-gallery-test";

    private final List<String> ops = new ArrayList<>();
    private final List<String> logLines = new ArrayList<>();
    private final InMemoryObjectStorage storage = new InMemoryObjectStorage(ops);
    private final RecordingPublisher publisher = new RecordingPublisher(ops);
    private final ImageLimits limits = new ImageLimits(1024 * 1024, 10_000, 10_000, 40_000_000);
    private final PhotoProcessor processor = new PhotoProcessor(BUCKET, limits, storage, new ImageDecoder(limits),
            new ImageRenderer(Watermark.fromClasspath()), publisher,
            new StructuredLog(logLines::add, Clock.fixed(Instant.parse("2026-11-25T10:00:00Z"), ZoneOffset.UTC)),
            Clock.fixed(Instant.parse("2026-11-25T10:00:00Z"), ZoneOffset.UTC));

    private final UUID album = UUID.randomUUID();
    private final UUID photo = UUID.randomUUID();
    private final UUID upload = UUID.randomUUID();
    private final String key = S3Events.originalKey(album, photo, upload);
    private final ProcessedKeys out = ProcessedKeys.of(new OriginalKey(album, photo, upload));

    @Test
    void publishesOnlyAfterBothWritesInThatOrder() {
        storage.putOriginal(key, TestImages.jpeg(3000, 2000));

        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.PROCESSED);

        assertThat(ops).containsExactly(
                "head " + key,
                "get " + key,
                "put " + out.previewKey(),
                "put " + out.watermarkedKey(),
                "publish " + photo);
        PhotoProcessedEvent e = publisher.published().get(0);
        assertThat(e.eventId()).isEqualTo(EventIds.stable(photo, upload, "photo.processed"));
        assertThat(e.albumId()).isEqualTo(album);
        assertThat(e.originalKey()).isEqualTo(key);
        assertThat(e.previewKey()).isEqualTo(out.previewKey());
        assertThat(e.watermarkedKey()).isEqualTo(out.watermarkedKey());
    }

    @Test
    void neverWritesOrModifiesTheOriginal() {
        byte[] original = TestImages.jpeg(500, 400);
        storage.putOriginal(key, original);
        processor.process(BUCKET, key);
        assertThat(storage.get(key)).contains(original);
        assertThat(ops).noneMatch(op -> op.startsWith("put originals/"));
    }

    @Test
    void failedSecondWriteMeansNoEventAndATransientFailure() {
        storage.putOriginal(key, TestImages.jpeg(800, 600));
        storage.failPuts(out.watermarkedKey(), 1);

        assertThatThrownBy(() -> processor.process(BUCKET, key)).isInstanceOf(IllegalStateException.class);

        assertThat(publisher.published()).isEmpty();
        assertThat(ops).doesNotContain("publish " + photo);
    }

    @Test
    void failedFirstWriteStopsBeforeTheSecondWrite() {
        storage.putOriginal(key, TestImages.jpeg(800, 600));
        storage.failPuts(out.previewKey(), 1);

        assertThatThrownBy(() -> processor.process(BUCKET, key)).isInstanceOf(IllegalStateException.class);

        assertThat(ops).doesNotContain("put " + out.watermarkedKey());
        assertThat(publisher.published()).isEmpty();
    }

    @Test
    void publishFailureIsTransientAndTheRetryRepublishesTheSameEventId() {
        storage.putOriginal(key, TestImages.jpeg(800, 600));
        publisher.failPublishes(photo, 1);

        assertThatThrownBy(() -> processor.process(BUCKET, key)).isInstanceOf(IllegalStateException.class);
        byte[] previewAfterFirstAttempt = storage.get(out.previewKey()).orElseThrow();

        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.PROCESSED);

        assertThat(publisher.published()).hasSize(1);
        assertThat(publisher.published().get(0).eventId()).isEqualTo(EventIds.stable(photo, upload, "photo.processed"));
        // Same keys rewritten, not new ones; output is identical within this JVM.
        assertThat(storage.objects().keySet()).containsExactlyInAnyOrder(key, out.previewKey(), out.watermarkedKey());
        assertThat(storage.get(out.previewKey())).contains(previewAfterFirstAttempt);
    }

    @Test
    void duplicateEventsRewriteTheSameKeysAndRepublishTheSameEventId() {
        storage.putOriginal(key, TestImages.png(640, 480));

        processor.process(BUCKET, key);
        processor.process(BUCKET, key);

        assertThat(publisher.published()).hasSize(2);
        assertThat(publisher.published().get(0).eventId()).isEqualTo(publisher.published().get(1).eventId());
        assertThat(storage.objects()).hasSize(3); // original + the same two processed keys
    }

    // ---------- permanent rejections: structured log, no outputs, no event, no throw ----------

    @Test
    void invalidImageIsRejectedWithIdsAndReasonInTheLog() throws Exception {
        storage.putOriginal(key, "not an image".getBytes());

        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);

        assertNothingWrittenOrPublished();
        JsonNode line = onlyRejectionLine();
        assertThat(line.get("level").asText()).isEqualTo("WARN");
        assertThat(line.get("reason").asText()).isEqualTo("UNSUPPORTED_FORMAT");
        assertThat(line.get("albumId").asText()).isEqualTo(album.toString());
        assertThat(line.get("photoId").asText()).isEqualTo(photo.toString());
        assertThat(line.get("uploadId").asText()).isEqualTo(upload.toString());
        assertThat(line.get("key").asText()).isEqualTo(key);
        assertThat(line.get("retryable").asBoolean()).isFalse();
        assertThat(line.get("albumImpact").asText()).contains("FINALIZING");
    }

    @Test
    void cmykJpegIsRejectedWithUnsupportedColorSpaceInTheLog() throws Exception {
        storage.putOriginal(key, TestImages.resource("/fixtures/cmyk.jpg"));

        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);

        JsonNode line = onlyRejectionLine();
        assertThat(line.get("reason").asText()).isEqualTo("UNSUPPORTED_COLOR_SPACE");
        assertThat(line.get("photoId").asText()).isEqualTo(photo.toString());
        assertThat(line.get("uploadId").asText()).isEqualTo(upload.toString());
        assertNothingWrittenOrPublished();
    }

    @Test
    void decompressionBombIsRejectedByDimensions() throws Exception {
        storage.putOriginal(key, TestImages.pngHeaderOnly(100_000, 100_000));
        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);
        assertThat(onlyRejectionLine().get("reason").asText()).isEqualTo("DIMENSIONS_TOO_LARGE");
        assertNothingWrittenOrPublished();
    }

    @Test
    void missingObjectIsRejectedNotRetried() throws Exception {
        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);
        assertThat(onlyRejectionLine().get("reason").asText()).isEqualTo("OBJECT_MISSING");
        assertThat(onlyRejectionLine().get("photoId").asText()).isEqualTo(photo.toString());
    }

    @Test
    void oversizedObjectIsRejectedFromHeadObjectWithoutDownloading() throws Exception {
        storage.putOriginal(key, new byte[(int) limits.maxObjectBytes() + 1]);
        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);
        assertThat(onlyRejectionLine().get("reason").asText()).isEqualTo("OBJECT_TOO_LARGE");
        assertThat(ops).containsExactly("head " + key, "publish-rejected " + photo + " OBJECT_TOO_LARGE"); // never fetched the body
    }

    @Test
    void bodyLargerThanHeadObjectClaimedIsStillCaughtWhileReading() throws Exception {
        storage.putOriginal(key, new byte[(int) limits.maxObjectBytes() + 10]);
        storage.reportHeadSize(key, 100);
        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);
        assertThat(onlyRejectionLine().get("reason").asText()).isEqualTo("OBJECT_TOO_LARGE");
    }

    @Test
    void processedPrefixKeyIsIgnoredSoOutputsCanNeverRetriggerProcessing() throws Exception {
        assertThat(processor.process(BUCKET, out.previewKey())).isEqualTo(Outcome.REJECTED);
        JsonNode line = onlyRejectionLine();
        assertThat(line.get("reason").asText()).isEqualTo("NOT_AN_ORIGINALS_KEY");
        assertThat(line.get("photoId").isNull()).isTrue();
        assertThat(ops).isEmpty(); // not even a HeadObject, and no event: nothing identifies a photo
        assertThat(publisher.rejected()).isEmpty();
    }

    @Test
    void wrongBucketIsRejected() throws Exception {
        storage.putOriginal(key, TestImages.jpeg(100, 100));
        assertThat(processor.process("someone-elses-bucket", key)).isEqualTo(Outcome.REJECTED);
        assertThat(onlyRejectionLine().get("reason").asText()).isEqualTo("WRONG_BUCKET");
        assertThat(ops).isEmpty(); // no S3 call and no event for a bucket that is not ours
        assertThat(publisher.rejected()).isEmpty();
    }

    @Test
    void identifiableRejectionIsPublishedAsPhotoRejectedWithStableId() throws Exception {
        storage.putOriginal(key, "this is not an image".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED);
        assertThat(publisher.rejected()).singleElement().satisfies(e -> {
            assertThat(e.photoId()).isEqualTo(photo);
            assertThat(e.reason()).isEqualTo("UNSUPPORTED_FORMAT");
            assertThat(e.originalKey()).isEqualTo(key);
            assertThat(e.eventId()).isEqualTo(com.photogallery.events.EventIds.stable(photo, e.uploadId(), "photo.rejected"));
        });
        assertThat(publisher.published()).isEmpty();
        assertThat(ops).noneMatch(op -> op.startsWith("put"));
    }

    @Test
    void failedRejectedPublishIsTransient_soLambdaRetries() throws Exception {
        storage.putOriginal(key, "this is not an image".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        publisher.failPublishes(photo, 1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> processor.process(BUCKET, key))
                .isInstanceOf(IllegalStateException.class);
        assertThat(processor.process(BUCKET, key)).isEqualTo(Outcome.REJECTED); // the retry publishes it
        assertThat(publisher.rejected()).hasSize(1);
    }

    private void assertNothingWrittenOrPublished() {
        assertThat(ops).noneMatch(op -> op.startsWith("put"));
        assertThat(publisher.published()).isEmpty();
    }

    private JsonNode onlyRejectionLine() throws Exception {
        ObjectMapper json = new ObjectMapper();
        List<JsonNode> rejections = new ArrayList<>();
        for (String l : logLines) {
            JsonNode n = json.readTree(l);
            if (n.get("event").asText().equals("photo.rejected")) {
                rejections.add(n);
            }
        }
        assertThat(rejections).hasSize(1);
        return rejections.get(0);
    }
}
