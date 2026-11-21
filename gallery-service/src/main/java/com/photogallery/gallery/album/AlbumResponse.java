package com.photogallery.gallery.album;

import java.time.Instant;
import java.util.UUID;

public record AlbumResponse(
        UUID id,
        String title,
        AlbumStatus status,
        UUID ownerId,
        long photoCount,
        Integer expectedPhotoCount,
        Instant finalizedAt,
        Instant createdAt) {

    public static AlbumResponse of(Album a, long photoCount) {
        return new AlbumResponse(
                a.getId(), a.getTitle(), a.getStatus(), a.getOwnerId(), photoCount,
                a.getExpectedPhotoCount(), a.getFinalizedAt(), a.getCreatedAt());
    }
}
