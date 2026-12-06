package com.photogallery.gallery.photo;

import com.photogallery.gallery.access.AlbumAuthorizer;
import com.photogallery.gallery.album.Album;
import com.photogallery.gallery.album.AlbumRepository;
import com.photogallery.gallery.album.AlbumStatus;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.storage.ObjectStore;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side. Owners see everything including an owner-only original URL. Clients see only PROCESSED photos
 * of READY albums, and only the two watermarked derivatives.
 */
@Service
public class PhotoQueryService {

    private static final Sort STABLE_ORDER = Sort.by("createdAt", "id");

    private final AlbumRepository albums;
    private final PhotoRepository photos;
    private final AlbumAuthorizer authorizer;
    private final ObjectStore store;

    public PhotoQueryService(AlbumRepository albums, PhotoRepository photos, AlbumAuthorizer authorizer, ObjectStore store) {
        this.albums = albums;
        this.photos = photos;
        this.authorizer = authorizer;
        this.store = store;
    }

    @Transactional(readOnly = true)
    public PhotoPage listPhotos(UUID albumId, CurrentUser user, int page, int size) {
        Album album = albums.findById(albumId).orElseThrow(AlbumAuthorizer::albumNotFound);
        authorizer.requireViewer(album, user);
        PageRequest pageable = PageRequest.of(page, size, STABLE_ORDER);

        if (authorizer.isOwner(album, user)) {
            Page<Photo> result = photos.findByAlbumId(albumId, pageable);
            return new PhotoPage(result.map(this::ownerView).getContent(), page, size, result.getTotalElements());
        }
        if (album.getStatus() != AlbumStatus.READY) {
            return new PhotoPage(List.of(), page, size, 0); // clients only see finished galleries
        }
        Page<Photo> result = photos.findByAlbumIdAndStatus(albumId, PhotoStatus.PROCESSED, pageable);
        return new PhotoPage(result.map(this::clientView).getContent(), page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PhotoStatusResponse status(UUID photoId, CurrentUser user) {
        Photo photo = photos.findById(photoId).orElseThrow(PhotoLifecycleService::photoNotFound);
        Album album = albums.findById(photo.getAlbumId()).orElseThrow(PhotoLifecycleService::photoNotFound);
        if (authorizer.isOwner(album, user)) {
            return PhotoStatusResponse.forOwner(photo);
        }
        boolean clientMayView = authorizer.canView(album, user)
                && album.getStatus() == AlbumStatus.READY
                && photo.getStatus() == PhotoStatus.PROCESSED;
        if (!clientMayView) {
            throw PhotoLifecycleService.photoNotFound();
        }
        return PhotoStatusResponse.of(photo);
    }

    private PhotoView ownerView(Photo p) {
        boolean processed = p.getStatus() == PhotoStatus.PROCESSED;
        boolean hasOriginal = p.getStatus() != PhotoStatus.PENDING_UPLOAD;
        return new PhotoView(
                p.getId(), p.getStatus(), p.getOriginalFilename(), p.getFailureReason(), p.getCreatedAt(),
                hasOriginal ? store.presignDownload(p.getOriginalKey()) : null,
                processed ? store.presignDownload(p.getPreviewKey()) : null,
                processed ? store.presignDownload(p.getWatermarkedKey()) : null);
    }

    private PhotoView clientView(Photo p) {
        return new PhotoView(
                p.getId(), null, null, null, p.getCreatedAt(),
                null,
                store.presignDownload(p.getPreviewKey()),
                store.presignDownload(p.getWatermarkedKey()));
    }
}
