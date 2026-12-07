package com.photogallery.gallery.storage;

/**
 * S3 refused a HeadObject with 403. On AWS this usually means the role lacks {@code s3:ListBucket} (then S3 hides
 * whether the key exists) or {@code s3:GetObject} on the key. Treated as a server-side configuration error (HTTP 500),
 * never as "object missing", so a permission problem cannot be mistaken for an incomplete upload.
 */
public class ObjectStoreAccessDeniedException extends RuntimeException {

    public ObjectStoreAccessDeniedException(String key, Throwable cause) {
        super("S3 HeadObject on '" + key + "' returned 403 Forbidden. The service role needs s3:GetObject on the key "
                + "and s3:ListBucket on the bucket (scoped to the key prefix); without ListBucket S3 returns 403 "
                + "instead of 404 for a missing object.", cause);
    }
}
