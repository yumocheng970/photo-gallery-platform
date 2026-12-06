package com.photogallery.gallery.events;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import com.photogallery.gallery.album.Album;
import com.photogallery.gallery.album.AlbumReadiness;
import com.photogallery.gallery.album.AlbumRepository;
import com.photogallery.gallery.photo.Photo;
import com.photogallery.gallery.photo.PhotoRepository;
import com.photogallery.gallery.photo.PhotoStatus;
import com.photogallery.gallery.storage.S3KeyFactory;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies photo.processed / photo.rejected in ONE short transaction, in the order required by spec §5 rule 2:
 * <ol>
 *   <li>lock the album row FIRST ({@code SELECT ... FOR UPDATE});</li>
 *   <li>validate photo + upload identity; unknown/deleted photo or older upload attempt: discard, no state change;</li>
 *   <li>dedupe marker via {@code INSERT ... ON CONFLICT DO NOTHING}; 0 rows: duplicate, stop;</li>
 *   <li>advance the photo (transition table; PROCESSED and FAILED are mutually exclusive terminals);</li>
 *   <li>decide READY and insert the album.ready outbox row in the same transaction.</li>
 * </ol>
 * The listener acknowledges the Kafka offset only after this method returns, i.e. after the DB commit.
 *
 * <p><b>"First wins" for PROCESSED vs FAILED</b> means the first state transition that COMMITS under the album row
 * lock. photo.processed and photo.rejected travel on different topics, which Kafka does not order relative to each
 * other, so this is not necessarily the event that was produced first.
 */
@Service
public class PhotoEventService {

    private static final Logger log = LoggerFactory.getLogger(PhotoEventService.class);

    private final AlbumRepository albums;
    private final PhotoRepository photos;
    private final ProcessedEventMarkers markers;
    private final AlbumReadiness readiness;
    private final Clock clock;

    public PhotoEventService(AlbumRepository albums, PhotoRepository photos, ProcessedEventMarkers markers,
                             AlbumReadiness readiness, Clock clock) {
        this.albums = albums;
        this.photos = photos;
        this.markers = markers;
        this.readiness = readiness;
        this.clock = clock;
    }

    @Transactional
    public EventOutcome applyProcessed(PhotoProcessedEvent e, RecordRef ref) {
        Optional<Album> album = albums.findByIdForUpdate(e.albumId());
        Optional<Photo> photo = album.flatMap(a -> matchingPhoto(e.albumId(), e.photoId(), e.uploadId()));
        if (photo.isEmpty()) {
            return discard(e.eventType(), e.eventId(), e.albumId(), e.photoId(), e.uploadId(), ref);
        }
        Photo p = photo.get();
        requireKey("originalKey", e.originalKey(), p.getOriginalKey());
        requireKey("previewKey", e.previewKey(), S3KeyFactory.previewKey(e.albumId(), e.photoId(), e.uploadId()));
        requireKey("watermarkedKey", e.watermarkedKey(),
                S3KeyFactory.watermarkedKey(e.albumId(), e.photoId(), e.uploadId()));

        if (!markers.markFirstSeen(e.eventId(), e.eventType(), e.albumId(), e.photoId(), e.uploadId())) {
            log.info("photo event duplicate eventId={} type={} photoId={} at={}", e.eventId(), e.eventType(), e.photoId(), ref);
            return EventOutcome.DUPLICATE;
        }
        PhotoStatus before = p.getStatus();
        if (!p.markProcessed(e.previewKey(), e.watermarkedKey(), clock.instant())) {
            return conflict(e.eventType(), e.eventId(), p, before, PhotoStatus.PROCESSED, ref);
        }
        boolean ready = readiness.markReadyIfComplete(album.get());
        log.info("photo event applied eventId={} type={} albumId={} photoId={} {}->PROCESSED albumReady={} at={}",
                e.eventId(), e.eventType(), e.albumId(), e.photoId(), before, ready, ref);
        return EventOutcome.APPLIED;
    }

    @Transactional
    public EventOutcome applyRejected(PhotoRejectedEvent e, RecordRef ref) {
        Optional<Album> album = albums.findByIdForUpdate(e.albumId());
        Optional<Photo> photo = album.flatMap(a -> matchingPhoto(e.albumId(), e.photoId(), e.uploadId()));
        if (photo.isEmpty()) {
            return discard(e.eventType(), e.eventId(), e.albumId(), e.photoId(), e.uploadId(), ref);
        }
        Photo p = photo.get();
        requireKey("originalKey", e.originalKey(), p.getOriginalKey());

        if (!markers.markFirstSeen(e.eventId(), e.eventType(), e.albumId(), e.photoId(), e.uploadId())) {
            log.info("photo event duplicate eventId={} type={} photoId={} at={}", e.eventId(), e.eventType(), e.photoId(), ref);
            return EventOutcome.DUPLICATE;
        }
        PhotoStatus before = p.getStatus();
        if (!p.markFailed(e.reason(), clock.instant())) {
            return conflict(e.eventType(), e.eventId(), p, before, PhotoStatus.FAILED, ref);
        }
        // A FAILED photo can never make an album READY, so there is no READY check here.
        log.warn("photo event applied eventId={} type={} albumId={} photoId={} {}->FAILED reason={} albumStatus={} at={}",
                e.eventId(), e.eventType(), e.albumId(), e.photoId(), before, e.reason(), album.get().getStatus(), ref);
        return EventOutcome.APPLIED;
    }

    /** The photo row only counts if it is in this album AND is the same upload attempt as the event. */
    private Optional<Photo> matchingPhoto(UUID albumId, UUID photoId, UUID uploadId) {
        return photos.findById(photoId)
                .filter(p -> p.getAlbumId().equals(albumId))
                .filter(p -> p.getUploadId().equals(uploadId));
    }

    private static void requireKey(String field, String actual, String expected) {
        if (!expected.equals(actual)) {
            throw new InvalidEventException(field + " does not match the photo row (expected " + expected + ")");
        }
    }

    private static EventOutcome discard(String type, UUID eventId, UUID albumId, UUID photoId, UUID uploadId, RecordRef ref) {
        log.info("photo event discarded (unknown/deleted photo or older upload) eventId={} type={} albumId={} photoId={} uploadId={} at={}",
                eventId, type, albumId, photoId, uploadId, ref);
        return EventOutcome.DISCARDED;
    }

    private static EventOutcome conflict(String type, UUID eventId, Photo p, PhotoStatus current, PhotoStatus attempted,
                                         RecordRef ref) {
        log.warn("photo event conflict: first committed terminal state wins eventId={} type={} albumId={} photoId={} uploadId={} "
                        + "currentStatus={} attemptedStatus={} topic={} partition={} offset={}",
                eventId, type, p.getAlbumId(), p.getId(), p.getUploadId(), current, attempted,
                ref.topic(), ref.partition(), ref.offset());
        return EventOutcome.CONFLICT;
    }
}
