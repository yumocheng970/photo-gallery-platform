package com.photogallery.imagelambda.pipeline;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import com.photogallery.imagelambda.RejectedException;
import com.photogallery.imagelambda.RejectionReason;
import com.photogallery.imagelambda.image.DecodedImage;
import com.photogallery.imagelambda.image.ImageDecoder;
import com.photogallery.imagelambda.image.ImageLimits;
import com.photogallery.imagelambda.image.ImageRenderer;
import com.photogallery.imagelambda.image.RenderedJpeg;
import com.photogallery.imagelambda.key.OriginalKey;
import com.photogallery.imagelambda.key.ProcessedKeys;
import com.photogallery.imagelambda.log.StructuredLog;
import com.photogallery.imagelambda.publish.ProcessedEventPublisher;
import com.photogallery.imagelambda.storage.ObjectStorage;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Processes ONE original object. Two kinds of failure, handled differently:
 * <ul>
 *   <li><b>Permanent</b> ({@link RejectedException}): logged with ids and a reason code, published as a
 *       {@code photo.rejected} event when the key identifies an upload, then reported as {@link Outcome#REJECTED}.
 *       Retrying cannot help, so it is not thrown.</li>
 *   <li><b>Transient</b> (any other exception: S3 errors, publish failure, unexpected bugs): propagates, so the
 *       batch fails and Lambda retries. A retry recomputes and overwrites the same two keys and republishes the same
 *       stable eventId, so it is safe.</li>
 * </ul>
 *
 * Ordering guarantee: both outputs are rendered first, then written, and only after BOTH writes return is the event
 * published. A failed write therefore never produces an event, which is what lets gallery-service treat a valid
 * event as proof that both processed objects exist (spec §3.2).
 */
public class PhotoProcessor {

    static final String ALBUM_IMPACT =
            "A photo.rejected event marks the photo FAILED. A DRAFT album cannot be finalized until the owner deletes it; "
                    + "a FINALIZING album containing it never becomes READY (no recovery path in the MVP).";

    private final String bucket;
    private final ImageLimits limits;
    private final ObjectStorage storage;
    private final ImageDecoder decoder;
    private final ImageRenderer renderer;
    private final ProcessedEventPublisher publisher;
    private final StructuredLog log;
    private final Clock clock;

    public PhotoProcessor(String bucket, ImageLimits limits, ObjectStorage storage, ImageDecoder decoder,
                          ImageRenderer renderer, ProcessedEventPublisher publisher, StructuredLog log, Clock clock) {
        this.bucket = bucket;
        this.limits = limits;
        this.storage = storage;
        this.decoder = decoder;
        this.renderer = renderer;
        this.publisher = publisher;
        this.log = log;
        this.clock = clock;
    }

    public Outcome process(String eventBucket, String key) {
        Optional<OriginalKey> parsed = OriginalKey.parse(key);
        try {
            if (!bucket.equals(eventBucket)) {
                throw new RejectedException(RejectionReason.WRONG_BUCKET, "Expected bucket " + bucket);
            }
            OriginalKey original = parsed.orElseThrow(() -> new RejectedException(
                    RejectionReason.NOT_AN_ORIGINALS_KEY, "Key is not originals/{albumId}/{photoId}/{uploadId}/source"));
            process(original);
            return Outcome.PROCESSED;
        } catch (RejectedException e) {
            logRejection(eventBucket, key, parsed.orElse(null), e);
            // Only an identifiable upload in OUR bucket gets an event; a foreign key or bucket has nothing to mark.
            // A publish failure propagates as transient: Lambda retries, and the rejection is re-evaluated.
            if (parsed.isPresent() && e.reason() != RejectionReason.WRONG_BUCKET) {
                OriginalKey o = parsed.get();
                publisher.publish(PhotoRejectedEvent.of(o.albumId(), o.photoId(), o.uploadId(), o.key(),
                        e.reason().name(), e.getMessage(), clock.instant()));
            }
            return Outcome.REJECTED;
        }
    }

    private void process(OriginalKey original) throws RejectedException {
        String key = original.key();

        long size = storage.sizeOf(key).orElseThrow(() -> new RejectedException(
                RejectionReason.OBJECT_MISSING, "HeadObject: no such key"));
        if (size > limits.maxObjectBytes()) {
            throw new RejectedException(RejectionReason.OBJECT_TOO_LARGE,
                    "HeadObject size " + size + " > limit " + limits.maxObjectBytes());
        }
        byte[] bytes = storage.readAtMost(key, limits.maxObjectBytes()).orElseThrow(() -> new RejectedException(
                RejectionReason.OBJECT_MISSING, "GetObject: no such key"));
        if (bytes.length > limits.maxObjectBytes()) { // body larger than HeadObject claimed
            throw new RejectedException(RejectionReason.OBJECT_TOO_LARGE,
                    "Body exceeds limit " + limits.maxObjectBytes() + " while reading");
        }

        DecodedImage image = decoder.decode(bytes);
        // Render both before writing either, so a render failure leaves no partial output behind.
        RenderedJpeg preview = renderer.render(image.image(), ImageRenderer.PREVIEW_MAX_SIDE);
        RenderedJpeg display = renderer.render(image.image(), ImageRenderer.DISPLAY_MAX_SIDE);

        ProcessedKeys out = ProcessedKeys.of(original);
        storage.putJpeg(out.previewKey(), preview.bytes());
        storage.putJpeg(out.watermarkedKey(), display.bytes());

        // Only now, after BOTH writes returned successfully.
        PhotoProcessedEvent event = PhotoProcessedEvent.of(original.albumId(), original.photoId(), original.uploadId(),
                key, out.previewKey(), out.watermarkedKey(), clock.instant());
        publisher.publish(event);

        Map<String, Object> fields = ids(original);
        fields.put("eventId", event.eventId());
        fields.put("format", image.format());
        fields.put("storedSize", image.storedWidth() + "x" + image.storedHeight());
        fields.put("exifOrientation", image.orientation());
        fields.put("preview", Map.of("key", out.previewKey(), "size", preview.width() + "x" + preview.height()));
        fields.put("watermarked", Map.of("key", out.watermarkedKey(), "size", display.width() + "x" + display.height()));
        log.info("photo.processed", fields);
    }

    private void logRejection(String eventBucket, String key, OriginalKey original, RejectedException e) {
        Map<String, Object> fields = ids(original);
        fields.put("reason", e.reason().name());
        fields.put("detail", e.getMessage());
        fields.put("bucket", eventBucket);
        fields.put("key", key);
        fields.put("retryable", false);
        fields.put("albumImpact", ALBUM_IMPACT);
        log.warn("photo.rejected", fields);
    }

    /** albumId/photoId/uploadId are always present as fields (null when the key could not be parsed). */
    private static Map<String, Object> ids(OriginalKey original) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("albumId", original == null ? null : original.albumId());
        fields.put("photoId", original == null ? null : original.photoId());
        fields.put("uploadId", original == null ? null : original.uploadId());
        return fields;
    }
}
