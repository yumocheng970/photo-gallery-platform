package com.photogallery.gallery.photo;

import java.util.UUID;

public record PhotoStatusResponse(UUID photoId, UUID albumId, PhotoStatus status) {

    public static PhotoStatusResponse of(Photo p) {
        return new PhotoStatusResponse(p.getId(), p.getAlbumId(), p.getStatus());
    }
}
