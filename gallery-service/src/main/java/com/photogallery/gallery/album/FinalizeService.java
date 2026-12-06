package com.photogallery.gallery.album;

import com.photogallery.gallery.access.AlbumAuthorizer;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.ConflictException;
import com.photogallery.gallery.photo.Photo;
import com.photogallery.gallery.photo.PhotoRepository;
import com.photogallery.gallery.photo.PhotoStatus;
import com.photogallery.gallery.photo.UploadVerifier;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finalization in two explicit steps so no S3 call ever runs under the album row lock:
 * <ol>
 *   <li>{@link #preflight}: no transaction; snapshot the photo set and HeadObject every PENDING_UPLOAD original.</li>
 *   <li>{@link #commit}: short transaction; lock the album FIRST, re-check owner/DRAFT and that the photo set
 *       still equals the snapshot, then DRAFT -> FINALIZING and freeze the count.</li>
 * </ol>
 * Upload creation and photo deletion take the same album lock, so no photo can appear or vanish between
 * the final check and the freeze.
 */
@Service
public class FinalizeService {

    private final AlbumRepository albums;
    private final PhotoRepository photos;
    private final AlbumAuthorizer authorizer;
    private final UploadVerifier uploadVerifier;
    private final AlbumReadiness readiness;
    private final TransactionTemplate tx;
    private final Clock clock;

    public FinalizeService(AlbumRepository albums, PhotoRepository photos, AlbumAuthorizer authorizer,
                           UploadVerifier uploadVerifier, AlbumReadiness readiness, TransactionTemplate tx, Clock clock) {
        this.readiness = readiness;
        this.albums = albums;
        this.photos = photos;
        this.authorizer = authorizer;
        this.uploadVerifier = uploadVerifier;
        this.tx = tx;
        this.clock = clock;
    }

    public AlbumResponse finalizeAlbum(UUID albumId, CurrentUser user) {
        return commit(albumId, user, preflight(albumId, user));
    }

    /** Photo set as seen before the remote checks: photoId -> uploadId, plus which pending uploads were verified. */
    public record Snapshot(Map<UUID, UUID> uploadIdsByPhotoId, Set<UUID> verifiedPendingPhotoIds) {}

    public Snapshot preflight(UUID albumId, CurrentUser user) {
        Album album = albums.findById(albumId).orElseThrow(AlbumAuthorizer::albumNotFound);
        authorizer.requireOwner(album, user);
        requireDraft(album);

        List<Photo> current = photos.findByAlbumIdOrderByCreatedAtAscIdAsc(albumId);
        if (current.isEmpty()) {
            throw new ConflictException("ALBUM_EMPTY", "Album has no photos; upload at least one before finalizing");
        }

        List<UUID> failed = current.stream().filter(p -> p.getStatus() == PhotoStatus.FAILED).map(Photo::getId).toList();
        if (!failed.isEmpty()) {
            throw new ConflictException("PHOTOS_FAILED",
                    "These photos could not be processed; delete them (and re-upload if needed) before finalizing: " + failed);
        }

        Map<UUID, UUID> snapshot = new LinkedHashMap<>();
        Set<UUID> verified = new HashSet<>();
        List<UUID> problems = new ArrayList<>();
        for (Photo p : current) {
            snapshot.put(p.getId(), p.getUploadId());
            if (p.getStatus() == PhotoStatus.PENDING_UPLOAD) {
                // Remote call, outside any DB transaction.
                if (uploadVerifier.verify(p).isPresent()) {
                    problems.add(p.getId());
                } else {
                    verified.add(p.getId());
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new ConflictException("PHOTOS_NOT_UPLOADED",
                    "Upload or delete these photos before finalizing (object missing or not matching what was declared): "
                            + problems);
        }
        return new Snapshot(Map.copyOf(snapshot), Set.copyOf(verified));
    }

    public AlbumResponse commit(UUID albumId, CurrentUser user, Snapshot snapshot) {
        return tx.execute(status -> {
            Album album = albums.findByIdForUpdate(albumId).orElseThrow(AlbumAuthorizer::albumNotFound);
            authorizer.requireOwner(album, user);
            requireDraft(album);

            List<Photo> current = photos.findByAlbumIdOrderByCreatedAtAscIdAsc(albumId);
            Map<UUID, UUID> now = new LinkedHashMap<>();
            current.forEach(p -> now.put(p.getId(), p.getUploadId()));
            if (!now.equals(snapshot.uploadIdsByPhotoId())) {
                throw new ConflictException("PHOTO_SET_CHANGED",
                        "Album photos changed while finalizing; retry the request", true);
            }

            Instant ts = clock.instant();
            // Originals verified by HeadObject in preflight count as uploaded even if /complete was never called.
            for (Photo p : current) {
                if (snapshot.verifiedPendingPhotoIds().contains(p.getId())) {
                    p.markUploaded(ts);
                }
            }
            if (current.stream().anyMatch(p -> p.getStatus() == PhotoStatus.FAILED)) {
                // A photo.rejected event committed between preflight and this lock.
                throw new ConflictException("PHOTOS_FAILED", "A photo failed processing while finalizing; retry the request", true);
            }
            album.freeze(current.size(), ts);
            // Processing may already be complete (events arrived before finalize): decide READY under the same lock.
            readiness.markReadyIfComplete(album);
            return AlbumResponse.of(album, current.size());
        });
    }

    private static void requireDraft(Album album) {
        if (!album.getStatus().canFinalize()) {
            throw new ConflictException("ALBUM_NOT_DRAFT", "Album is already " + album.getStatus());
        }
    }
}
