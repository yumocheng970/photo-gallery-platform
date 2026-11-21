package com.photogallery.gallery.photo;

import com.photogallery.gallery.storage.PresignedUpload;
import java.util.UUID;

public record UploadResponse(UUID photoId, UUID uploadId, PhotoStatus status, PresignedUpload upload) {}
