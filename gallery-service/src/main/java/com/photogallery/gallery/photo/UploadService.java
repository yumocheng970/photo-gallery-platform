package com.photogallery.gallery.photo;

import com.photogallery.gallery.access.AlbumAuthorizer;
import com.photogallery.gallery.album.Album;
import com.photogallery.gallery.album.AlbumRepository;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.ConflictException;
import com.photogallery.gallery.storage.ObjectStore;
import com.photogallery.gallery.storage.PresignedUpload;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class UploadService {

    private final AlbumRepository albums;
    private final PhotoRepository photos;
    private final AlbumAuthorizer authorizer;
    private final UploadPolicy policy;
    private final ObjectStore store;
    private final TransactionTemplate tx;
    private final Clock clock;

    public UploadService(AlbumRepository albums, PhotoRepository photos, AlbumAuthorizer authorizer,
                         UploadPolicy policy, ObjectStore store, TransactionTemplate tx, Clock clock) {
        this.albums = albums;
        this.photos = photos;
        this.authorizer = authorizer;
        this.policy = policy;
        this.store = store;
        this.tx = tx;
        this.clock = clock;
    }

    public UploadResponse createUpload(UUID albumId, CurrentUser user, UploadRequest request) {
        String contentType = policy.validate(request);

        // Short transaction: album lock FIRST (serializes with finalize), then owner/DRAFT check, then insert.
        Photo photo = tx.execute(status -> {
            Album album = albums.findByIdForUpdate(albumId).orElseThrow(AlbumAuthorizer::albumNotFound);
            authorizer.requireOwner(album, user);
            if (!album.getStatus().isEditable()) {
                throw new ConflictException("ALBUM_NOT_DRAFT", "Photos can only be added to a DRAFT album");
            }
            return photos.save(Photo.newPending(
                    albumId, request.filename().strip(), contentType, request.sizeBytes(), clock.instant()));
        });

        // After commit, outside the lock. (Presigning is local computation, but keep the rule simple.)
        PresignedUpload upload = store.presignUpload(photo.getOriginalKey(), contentType, request.sizeBytes());
        return new UploadResponse(photo.getId(), photo.getUploadId(), photo.getStatus(), upload);
    }
}
