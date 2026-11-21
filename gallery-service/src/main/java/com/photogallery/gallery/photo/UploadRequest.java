package com.photogallery.gallery.photo;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * What the client CLAIMS it will upload. Only used to sign the PUT and as metadata; the actual bytes are
 * checked by HeadObject (size/type) here and by decoding in image-lambda (Phase 2).
 */
public record UploadRequest(
        @NotBlank @Size(max = 255) @Pattern(regexp = "[^\\p{Cntrl}/\\\\]+", message = "must not contain control characters or path separators")
        String filename,
        @NotBlank @Size(max = 64) String contentType,
        @Positive long sizeBytes) {}
