package com.photogallery.gallery.photo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

/** {@code failureReason} is owner-only (null and omitted for clients, who only ever see PROCESSED photos). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PhotoStatusResponse(UUID photoId, UUID albumId, PhotoStatus status, String failureReason) {

    public static PhotoStatusResponse of(Photo p) {
        return new PhotoStatusResponse(p.getId(), p.getAlbumId(), p.getStatus(), null);
    }

    public static PhotoStatusResponse forOwner(Photo p) {
        return new PhotoStatusResponse(p.getId(), p.getAlbumId(), p.getStatus(), p.getFailureReason());
    }
}
