package com.photogallery.gallery.access;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.io.Serializable;
import java.util.UUID;

@Embeddable
public record AlbumAccessId(
        @Column(name = "album_id") UUID albumId,
        @Column(name = "client_id") UUID clientId) implements Serializable {}
