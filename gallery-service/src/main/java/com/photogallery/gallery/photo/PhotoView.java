package com.photogallery.gallery.photo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.UUID;

/**
 * One photo in a listing. Never exposes S3 keys. {@code originalUrl} and owner-only metadata are null
 * (and omitted from JSON) for clients.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PhotoView(
        UUID id,
        PhotoStatus status,
        String originalFilename,
        String failureReason,
        Instant createdAt,
        String originalUrl,
        String previewUrl,
        String watermarkedUrl) {}
