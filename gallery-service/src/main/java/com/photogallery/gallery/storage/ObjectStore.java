package com.photogallery.gallery.storage;

import java.util.Optional;

/**
 * Narrow storage seam. Methods that hit the network ({@link #head}) must never be called while holding
 * a DB lock; presigning is a local computation.
 */
public interface ObjectStore {

    /** Single-key, short-lived PUT that refuses to overwrite an existing object. */
    PresignedUpload presignUpload(String key, String contentType, long contentLength);

    /** Short-lived GET URL. Callers are responsible for authorizing which keys a user may read. */
    String presignDownload(String key);

    /** Network call (S3 HeadObject). Empty if the object does not exist. */
    Optional<StoredObject> head(String key);

    /** Best-effort delete; network call. */
    void delete(String key);
}
