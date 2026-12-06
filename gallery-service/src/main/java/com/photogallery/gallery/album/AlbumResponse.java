package com.photogallery.gallery.album;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code processedPhotoCount} / {@code failedPhotoCount} are owner-only progress fields (null and omitted for
 * clients). A FINALIZING album with {@code failedPhotoCount > 0} will not become READY (documented MVP limitation).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlbumResponse(
        UUID id,
        String title,
        AlbumStatus status,
        UUID ownerId,
        long photoCount,
        Integer expectedPhotoCount,
        Long processedPhotoCount,
        Long failedPhotoCount,
        Instant finalizedAt,
        Instant createdAt) {

    public static AlbumResponse of(Album a, long photoCount) {
        return new AlbumResponse(
                a.getId(), a.getTitle(), a.getStatus(), a.getOwnerId(), photoCount,
                a.getExpectedPhotoCount(), null, null, a.getFinalizedAt(), a.getCreatedAt());
    }

    public static AlbumResponse forOwner(Album a, long photoCount, long processed, long failed) {
        return new AlbumResponse(
                a.getId(), a.getTitle(), a.getStatus(), a.getOwnerId(), photoCount,
                a.getExpectedPhotoCount(), processed, failed, a.getFinalizedAt(), a.getCreatedAt());
    }
}
