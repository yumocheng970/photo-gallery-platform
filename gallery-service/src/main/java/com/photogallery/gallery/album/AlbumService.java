package com.photogallery.gallery.album;

import com.photogallery.gallery.access.AlbumAccessRepository;
import com.photogallery.gallery.access.AlbumAuthorizer;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.NotFoundException;
import com.photogallery.gallery.photo.PhotoRepository;
import com.photogallery.gallery.photo.PhotoStatus;
import com.photogallery.gallery.user.Role;
import com.photogallery.gallery.user.User;
import com.photogallery.gallery.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AlbumService {

    private final AlbumRepository albums;
    private final PhotoRepository photos;
    private final UserRepository users;
    private final AlbumAccessRepository access;
    private final AlbumAuthorizer authorizer;
    private final Clock clock;

    public AlbumService(AlbumRepository albums, PhotoRepository photos, UserRepository users,
                        AlbumAccessRepository access, AlbumAuthorizer authorizer, Clock clock) {
        this.albums = albums;
        this.photos = photos;
        this.users = users;
        this.access = access;
        this.authorizer = authorizer;
        this.clock = clock;
    }

    @Transactional
    public AlbumResponse create(CurrentUser owner, String title) {
        Album album = albums.save(Album.newDraft(owner.id(), title.strip(), clock.instant()));
        return AlbumResponse.of(album, 0);
    }

    @Transactional(readOnly = true)
    public AlbumResponse get(UUID albumId, CurrentUser user) {
        Album album = albums.findById(albumId).orElseThrow(AlbumAuthorizer::albumNotFound);
        authorizer.requireViewer(album, user);
        long count = photos.countByAlbumId(albumId);
        if (authorizer.isOwner(album, user)) {
            return AlbumResponse.forOwner(album, count,
                    photos.countByAlbumIdAndStatus(albumId, PhotoStatus.PROCESSED),
                    photos.countByAlbumIdAndStatus(albumId, PhotoStatus.FAILED));
        }
        return AlbumResponse.of(album, count);
    }

    /**
     * Owner grants a CLIENT read access. Does not touch photos, so no album row lock is needed.
     * Idempotent; re-granting a revoked grant re-activates it.
     */
    @Transactional
    public AccessGrantResponse grantAccess(UUID albumId, CurrentUser owner, String clientUsername) {
        Album album = albums.findById(albumId).orElseThrow(AlbumAuthorizer::albumNotFound);
        authorizer.requireOwner(album, owner);
        User client = users.findByUsername(clientUsername)
                .filter(u -> u.getRole() == Role.CLIENT)
                .orElseThrow(() -> new NotFoundException("Client user not found"));
        Instant now = clock.instant();
        access.upsertActiveGrant(albumId, client.getId(), now);
        return new AccessGrantResponse(albumId, client.getUsername());
    }

    public record AccessGrantResponse(UUID albumId, String clientUsername) {}
}
