package com.photogallery.gallery.access;

import com.photogallery.gallery.album.Album;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.NotFoundException;
import com.photogallery.gallery.user.Role;
import org.springframework.stereotype.Component;

/**
 * Per-album authorization, re-checked in gallery-service on every request even behind the gateway.
 * Denials are reported as 404 so a caller cannot learn whether someone else's album exists.
 */
@Component
public class AlbumAuthorizer {

    private final AlbumAccessRepository access;

    public AlbumAuthorizer(AlbumAccessRepository access) {
        this.access = access;
    }

    public boolean isOwner(Album album, CurrentUser user) {
        return user.role() == Role.PHOTOGRAPHER && album.isOwnedBy(user.id());
    }

    public boolean canView(Album album, CurrentUser user) {
        if (isOwner(album, user)) {
            return true;
        }
        return user.role() == Role.CLIENT && access.hasActiveGrant(album.getId(), user.id());
    }

    public void requireOwner(Album album, CurrentUser user) {
        if (!isOwner(album, user)) {
            throw albumNotFound();
        }
    }

    public void requireViewer(Album album, CurrentUser user) {
        if (!canView(album, user)) {
            throw albumNotFound();
        }
    }

    public static NotFoundException albumNotFound() {
        return new NotFoundException("Album not found");
    }
}
