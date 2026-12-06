package com.photogallery.gallery.album;

import com.photogallery.events.AlbumReadyEvent;
import com.photogallery.events.Topics;
import com.photogallery.gallery.outbox.OutboxWriter;
import com.photogallery.gallery.photo.PhotoRepository;
import com.photogallery.gallery.photo.PhotoStatus;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The single READY decision, used by BOTH finalize and the photo-event consumer (so both arrival orders work).
 * READY = album FINALIZING, no FAILED photo, and every photo of the frozen set PROCESSED. Decided from validated
 * events already in the DB, never by re-checking S3 (spec §3.2).
 */
@Component
public class AlbumReadiness {

    private static final Logger log = LoggerFactory.getLogger(AlbumReadiness.class);

    private final PhotoRepository photos;
    private final OutboxWriter outbox;
    private final Clock clock;

    public AlbumReadiness(PhotoRepository photos, OutboxWriter outbox, Clock clock) {
        this.photos = photos;
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * Caller MUST already hold this album's row lock in the current transaction; that lock is what makes the
     * check-then-act below race-free against finalize and against the other consumer threads.
     *
     * @return true if the album became READY in this call (and its album.ready outbox row was inserted)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markReadyIfComplete(Album album) {
        if (album.getStatus() != AlbumStatus.FINALIZING) {
            return false;
        }
        // JPQL counts auto-flush pending photo changes from this transaction first.
        long failed = photos.countByAlbumIdAndStatus(album.getId(), PhotoStatus.FAILED);
        long processed = photos.countByAlbumIdAndStatus(album.getId(), PhotoStatus.PROCESSED);
        if (failed > 0 || processed != album.getExpectedPhotoCount()) {
            return false;
        }
        Instant now = clock.instant();
        album.markReady(now);
        AlbumReadyEvent event = AlbumReadyEvent.of(album.getId(), album.getOwnerId(), album.getExpectedPhotoCount(), now);
        boolean inserted = outbox.append(event.eventId(), album.getId(), AlbumReadyEvent.EVENT_TYPE, Topics.ALBUM_READY, event);
        log.info("album.ready decided albumId={} photos={} outboxInserted={}", album.getId(), processed, inserted);
        return true;
    }
}
