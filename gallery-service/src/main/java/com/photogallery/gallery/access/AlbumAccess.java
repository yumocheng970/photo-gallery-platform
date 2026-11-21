package com.photogallery.gallery.access;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;

/** A revocable grant letting one CLIENT view one album. Active while revokedAt is null. */
@Entity
@Table(name = "album_access")
public class AlbumAccess {

    @EmbeddedId
    private AlbumAccessId id;

    @Column(name = "granted_at", nullable = false)
    private Instant grantedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected AlbumAccess() {}

    public AlbumAccessId getId() {
        return id;
    }

    public Instant getGrantedAt() {
        return grantedAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }
}
