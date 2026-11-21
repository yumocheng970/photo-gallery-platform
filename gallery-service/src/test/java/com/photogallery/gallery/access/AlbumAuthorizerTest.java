package com.photogallery.gallery.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.photogallery.gallery.album.Album;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.NotFoundException;
import com.photogallery.gallery.user.Role;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AlbumAuthorizerTest {

    private final AlbumAccessRepository access = mock(AlbumAccessRepository.class);
    private final AlbumAuthorizer authorizer = new AlbumAuthorizer(access);

    private final CurrentUser owner = new CurrentUser(UUID.randomUUID(), "alice", Role.PHOTOGRAPHER);
    private final CurrentUser otherPhotographer = new CurrentUser(UUID.randomUUID(), "bob", Role.PHOTOGRAPHER);
    private final CurrentUser client = new CurrentUser(UUID.randomUUID(), "carol", Role.CLIENT);
    private final Album album = Album.newDraft(owner.id(), "a", Instant.now());

    @Test
    void ownerCanViewAndManage() {
        assertThat(authorizer.isOwner(album, owner)).isTrue();
        assertThat(authorizer.canView(album, owner)).isTrue();
        authorizer.requireOwner(album, owner);
    }

    @Test
    void otherPhotographerGetsNotFoundAndGrantsAreNotConsulted() {
        assertThat(authorizer.canView(album, otherPhotographer)).isFalse();
        assertThatThrownBy(() -> authorizer.requireOwner(album, otherPhotographer)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> authorizer.requireViewer(album, otherPhotographer)).isInstanceOf(NotFoundException.class);
        verify(access, never()).hasActiveGrant(any(), any());
    }

    @Test
    void grantedClientCanViewButNeverManage() {
        when(access.hasActiveGrant(album.getId(), client.id())).thenReturn(true);
        assertThat(authorizer.canView(album, client)).isTrue();
        assertThat(authorizer.isOwner(album, client)).isFalse();
        assertThatThrownBy(() -> authorizer.requireOwner(album, client)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void ungrantedOrRevokedClientGetsNotFound() {
        when(access.hasActiveGrant(album.getId(), client.id())).thenReturn(false); // revoked == no active grant
        assertThatThrownBy(() -> authorizer.requireViewer(album, client)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void clientWithOwnersIdIsStillNotOwner() {
        // Role is part of the check: an ID match alone is not enough.
        CurrentUser spoof = new CurrentUser(owner.id(), "x", Role.CLIENT);
        assertThat(authorizer.isOwner(album, spoof)).isFalse();
    }
}
