package com.photogallery.gallery.photo;

import com.photogallery.gallery.access.AlbumAuthorizer;
import com.photogallery.gallery.album.Album;
import com.photogallery.gallery.album.AlbumRepository;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.ConflictException;
import com.photogallery.gallery.error.NotFoundException;
import com.photogallery.gallery.storage.ObjectStore;
import java.util.Optional;
import java.util.UUID;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Owner-driven photo state changes: optional /complete and deleting an abandoned pending upload. */
@Service
public class PhotoLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(PhotoLifecycleService.class);

    private final AlbumRepository albums;
    private final PhotoRepository photos;
    private final AlbumAuthorizer authorizer;
    private final UploadVerifier uploadVerifier;
    private final ObjectStore store;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PhotoLifecycleService(AlbumRepository albums, PhotoRepository photos, AlbumAuthorizer authorizer,
                                 UploadVerifier uploadVerifier, ObjectStore store, TransactionTemplate tx, Clock clock) {
        this.albums = albums;
        this.photos = photos;
        this.authorizer = authorizer;
        this.uploadVerifier = uploadVerifier;
        this.store = store;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * Optional fast-feedback hint from the client. Never trusted on its own: HeadObject (outside any
     * transaction) must confirm the object, then a short locked transaction advances PENDING_UPLOAD -> UPLOADED
     * conditionally. Idempotent, and never regresses PROCESSED.
     */
    public PhotoStatusResponse complete(UUID photoId, CurrentUser user) {
        Photo photo = photos.findById(photoId).orElseThrow(PhotoLifecycleService::photoNotFound);
        Album album = albums.findById(photo.getAlbumId()).orElseThrow(PhotoLifecycleService::photoNotFound);
        requireOwner(album, user);
        if (photo.getStatus() != PhotoStatus.PENDING_UPLOAD) {
            return PhotoStatusResponse.of(photo); // already past this step: no-op
        }

        Optional<String> problem = uploadVerifier.verify(photo); // network call, no lock held
        problem.ifPresent(reason -> {
            throw new ConflictException(reason, describe(reason), reason.equals("OBJECT_NOT_UPLOADED"));
        });

        return tx.execute(status -> {
            albums.findByIdForUpdate(photo.getAlbumId()).orElseThrow(PhotoLifecycleService::photoNotFound);
            Photo locked = photos.findById(photoId).orElseThrow(PhotoLifecycleService::photoNotFound);
            locked.markUploaded(clock.instant()); // conditional; no-op if already UPLOADED/PROCESSED
            return PhotoStatusResponse.of(locked);
        });
    }

    /**
     * Removes an abandoned upload or a permanently rejected (FAILED) photo so it no longer blocks finalize.
     * Only PENDING_UPLOAD or FAILED photos, and only in a DRAFT album.
     * The presigned PUT may still be used until it expires, so an object can appear after deletion; Phase 3
     * consumers must discard photo.processed events for unknown photos, and orphan cleanup is reconciliation's job.
     */
    public void deletePhoto(UUID photoId, CurrentUser user) {
        Photo photo = photos.findById(photoId).orElseThrow(PhotoLifecycleService::photoNotFound);
        String key = tx.execute(status -> {
            Album album = albums.findByIdForUpdate(photo.getAlbumId()).orElseThrow(PhotoLifecycleService::photoNotFound);
            requireOwner(album, user);
            Photo locked = photos.findById(photoId).orElseThrow(PhotoLifecycleService::photoNotFound);
            if (!album.getStatus().isEditable()) {
                throw new ConflictException("ALBUM_NOT_DRAFT", "Photos can only be deleted from a DRAFT album");
            }
            if (locked.getStatus() != PhotoStatus.PENDING_UPLOAD && locked.getStatus() != PhotoStatus.FAILED) {
                throw new ConflictException("PHOTO_NOT_DELETABLE",
                        "Only PENDING_UPLOAD or FAILED photos can be deleted, and only from a DRAFT album");
            }
            photos.delete(locked);
            return locked.getOriginalKey();
        });
        try {
            store.delete(key); // after commit, best effort
        } catch (RuntimeException e) {
            log.warn("Best-effort delete of original {} failed; left for reconciliation", key, e);
        }
    }

    private void requireOwner(Album album, CurrentUser user) {
        if (!authorizer.isOwner(album, user)) {
            throw photoNotFound();
        }
    }

    static NotFoundException photoNotFound() {
        return new NotFoundException("Photo not found");
    }

    private static String describe(String reason) {
        return switch (reason) {
            case "OBJECT_NOT_UPLOADED" -> "No uploaded object found for this photo yet";
            case "SIZE_MISMATCH" -> "Uploaded object size does not match the declared size";
            case "CONTENT_TYPE_MISMATCH" -> "Uploaded object content type does not match the declared type";
            default -> "Uploaded object failed verification";
        };
    }
}
