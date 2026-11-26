package com.photogallery.imagelambda;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.photogallery.events.EventIds;
import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.imagelambda.config.ImageLambdaFactory;
import com.photogallery.imagelambda.config.LambdaConfig;
import com.photogallery.imagelambda.handler.S3ObjectCreatedHandler;
import com.photogallery.imagelambda.handler.S3ObjectCreatedHandler.RetryableBatchFailureException;
import com.photogallery.imagelambda.key.OriginalKey;
import com.photogallery.imagelambda.key.ProcessedKeys;
import com.photogallery.imagelambda.log.StructuredLog;
import com.photogallery.imagelambda.storage.S3ObjectStorage;
import com.photogallery.imagelambda.support.FaultInjectingStorage;
import com.photogallery.imagelambda.support.RecordingPublisher;
import com.photogallery.imagelambda.support.S3Events;
import com.photogallery.imagelambda.support.TestImages;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * The real handler, real S3 client and real S3 API (LocalStack 4.14.0 with SigV4 validation on), with the event
 * parsed from real-format notification JSON. Not covered here: the S3 -> Lambda trigger itself, the Lambda runtime and
 * its retry policy (Phase 7-lite). The publisher is a recording test double; Kafka is Phase 3.
 */
class ImageLambdaLocalStackIT {

    private static final String BUCKET = "image-lambda-it";

    private static final LocalStackContainer LOCALSTACK =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"))
                    .withServices(LocalStackContainer.Service.S3)
                    .withEnv("S3_SKIP_SIGNATURE_VALIDATION", "0");

    private static S3Client s3;

    private final List<String> ops = new ArrayList<>();
    private final List<String> logLines = new ArrayList<>();
    private final RecordingPublisher publisher = new RecordingPublisher(ops);
    private FaultInjectingStorage storage;
    private S3ObjectCreatedHandler handler;
    private final UUID album = UUID.randomUUID();

    @BeforeAll
    static void start() {
        LOCALSTACK.start();
        LambdaConfig cfg = config();
        s3 = ImageLambdaFactory.s3Client(cfg); // the production client factory, pointed at LocalStack
        s3.createBucket(b -> b.bucket(BUCKET));
    }

    @AfterAll
    static void stop() {
        s3.close();
        LOCALSTACK.stop();
    }

    private static LambdaConfig config() {
        return LambdaConfig.fromEnv(Map.of(
                "S3_BUCKET", BUCKET,
                "AWS_REGION", LOCALSTACK.getRegion(),
                "S3_ENDPOINT", LOCALSTACK.getEndpoint().toString(),
                "S3_PATH_STYLE", "true",
                "S3_EMULATOR_ACCESS_KEY", LOCALSTACK.getAccessKey(),
                "S3_EMULATOR_SECRET_KEY", LOCALSTACK.getSecretKey()));
    }

    @org.junit.jupiter.api.BeforeEach
    void wire() {
        storage = new FaultInjectingStorage(new S3ObjectStorage(s3, BUCKET));
        handler = new S3ObjectCreatedHandler(ImageLambdaFactory.build(config(), storage, publisher,
                new StructuredLog(logLines::add, Clock.systemUTC()), Clock.systemUTC()));
    }

    private record Photo(UUID id, UUID upload, String key, ProcessedKeys out) {
    }

    private Photo upload(byte[] bytes, String declaredType) {
        UUID id = UUID.randomUUID();
        UUID upload = UUID.randomUUID();
        String key = S3Events.originalKey(album, id, upload);
        s3.putObject(b -> b.bucket(BUCKET).key(key).contentType(declaredType), RequestBody.fromBytes(bytes));
        return new Photo(id, upload, key, ProcessedKeys.of(new OriginalKey(album, id, upload)));
    }

    @Test
    void writesTwoWatermarkedJpegsUnderProcessedThenPublishes() throws Exception {
        Photo p = upload(TestImages.jpeg(3000, 2000), "image/jpeg");
        String originalEtag = s3.headObject(b -> b.bucket(BUCKET).key(p.key())).eTag();

        handler.handleRequest(S3Events.created(BUCKET, p.key()), null);

        assertJpeg(p.out().previewKey(), 400, 267);
        assertJpeg(p.out().watermarkedKey(), 2048, 1365);
        assertThat(keysUnder("processed/" + album + "/" + p.id() + "/"))
                .containsExactlyInAnyOrder(p.out().previewKey(), p.out().watermarkedKey());
        // Original untouched.
        assertThat(s3.headObject(b -> b.bucket(BUCKET).key(p.key())).eTag()).isEqualTo(originalEtag);
        assertThat(keysUnder("originals/" + album + "/")).containsExactly(p.key());

        PhotoProcessedEvent e = publisher.published().get(0);
        assertThat(e.eventId()).isEqualTo(EventIds.stable(p.id(), p.upload(), "photo.processed"));
        assertThat(e.previewKey()).isEqualTo(p.out().previewKey());
    }

    @Test
    void exifOrientedFixtureComesOutUprightThroughRealS3() throws Exception {
        Photo p = upload(TestImages.resource("/fixtures/exif/orientation-6.jpg"), "image/jpeg");

        handler.handleRequest(S3Events.created(BUCKET, p.key()), null);

        BufferedImage out = read(p.out().watermarkedKey());
        assertThat(out.getWidth()).isEqualTo(80);   // stored 120x80, upright 80x120, never upscaled
        assertThat(out.getHeight()).isEqualTo(120);
        // Red block (stored top-left) is top-right once rotated 90 degrees clockwise.
        assertThat(TestImages.meanRgb(out, 62, 2, 14, 14)[0]).isGreaterThan(200);
        assertThat(TestImages.meanRgb(out, 2, 2, 14, 14)[1]).isGreaterThan(200); // top-left is white
    }

    @Test
    void declaredContentTypeIsIgnored_pngUploadedAsJpegStillWorks_textAsJpegIsRejected() {
        Photo png = upload(TestImages.png(500, 500), "image/jpeg");
        Photo text = upload("not an image".getBytes(), "image/jpeg");

        handler.handleRequest(S3Events.created(BUCKET, png.key(), text.key()), null);

        assertThat(keysUnder("processed/" + album + "/" + png.id() + "/")).hasSize(2);
        assertThat(keysUnder("processed/" + album + "/" + text.id() + "/")).isEmpty();
        assertThat(publisher.published()).extracting(PhotoProcessedEvent::photoId).containsExactly(png.id());
        assertThat(logLines).anySatisfy(l -> assertThat(l).contains("photo.rejected")
                .contains(text.id().toString()).contains(text.upload().toString()).contains("UNSUPPORTED_FORMAT"));
    }

    @Test
    void duplicateEventRewritesTheSameTwoKeysAndRepublishesTheSameEventId() {
        Photo p = upload(TestImages.jpeg(1200, 900), "image/jpeg");

        handler.handleRequest(S3Events.created(BUCKET, p.key()), null);
        handler.handleRequest(S3Events.created(BUCKET, p.key()), null);

        assertThat(keysUnder("processed/" + album + "/" + p.id() + "/")).hasSize(2);
        assertThat(publisher.published()).hasSize(2)
                .extracting(PhotoProcessedEvent::eventId).containsOnly(EventIds.stable(p.id(), p.upload(), "photo.processed"));
    }

    @Test
    void batchWithATransientFailureProcessesTheRestThenTheRetryCompletes() {
        Photo p1 = upload(TestImages.jpeg(900, 600), "image/jpeg");
        Photo p2 = upload(TestImages.jpeg(900, 600), "image/jpeg");
        Photo p3 = upload(TestImages.png(600, 900), "image/png");
        storage.failPuts(p2.out().watermarkedKey(), 1);
        var event = S3Events.created(BUCKET, p1.key(), p2.key(), p3.key());

        assertThatThrownBy(() -> handler.handleRequest(event, null))
                .isInstanceOf(RetryableBatchFailureException.class)
                .hasMessageContaining(p2.key());
        assertThat(keysUnder("processed/" + album + "/" + p1.id() + "/")).hasSize(2);
        assertThat(keysUnder("processed/" + album + "/" + p3.id() + "/")).hasSize(2);
        assertThat(keysUnder("processed/" + album + "/" + p2.id() + "/")).containsExactly(p2.out().previewKey());
        assertThat(publisher.published()).extracting(PhotoProcessedEvent::photoId).containsExactly(p1.id(), p3.id());

        assertThatCode(() -> handler.handleRequest(event, null)).doesNotThrowAnyException();

        assertThat(keysUnder("processed/" + album + "/")).hasSize(6);
        assertThat(publisher.published()).extracting(PhotoProcessedEvent::photoId)
                .containsExactly(p1.id(), p3.id(), p1.id(), p2.id(), p3.id());
    }

    @Test
    void objectDeletedBeforeProcessingIsRejectedNotRetried() {
        UUID photo = UUID.randomUUID();
        UUID upload = UUID.randomUUID();
        String key = S3Events.originalKey(album, photo, upload);

        assertThatCode(() -> handler.handleRequest(S3Events.created(BUCKET, key), null)).doesNotThrowAnyException();

        assertThat(publisher.published()).isEmpty();
        assertThat(logLines).anySatisfy(l -> assertThat(l).contains("OBJECT_MISSING").contains(photo.toString()));
    }

    private void assertJpeg(String key, int w, int h) throws Exception {
        HeadObjectResponse head = s3.headObject(b -> b.bucket(BUCKET).key(key));
        assertThat(head.contentType()).isEqualTo("image/jpeg");
        BufferedImage img = read(key);
        assertThat(img.getWidth()).isEqualTo(w);
        assertThat(img.getHeight()).isEqualTo(h);
    }

    private BufferedImage read(String key) throws Exception {
        byte[] bytes = s3.getObjectAsBytes(b -> b.bucket(BUCKET).key(key)).asByteArray();
        return ImageIO.read(new ByteArrayInputStream(bytes));
    }

    private List<String> keysUnder(String prefix) {
        return s3.listObjectsV2(b -> b.bucket(BUCKET).prefix(prefix)).contents().stream().map(S3Object::key).toList();
    }
}
