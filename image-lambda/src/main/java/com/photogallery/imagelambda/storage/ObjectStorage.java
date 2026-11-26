package com.photogallery.imagelambda.storage;

import java.util.Optional;

/**
 * The few S3 operations the function needs, bound to one bucket. Implementations throw unchecked exceptions for
 * transient failures (network, 5xx, throttling); the handler turns those into a retry.
 */
public interface ObjectStorage {

    /** HeadObject. @return the object's size, or empty if it does not exist */
    Optional<Long> sizeOf(String key);

    /**
     * GetObject, reading at most {@code limit + 1} bytes so the caller can detect "larger than limit" without
     * buffering an unbounded body. @return empty if the object does not exist
     */
    Optional<byte[]> readAtMost(String key, long limit);

    /** PutObject with Content-Type image/jpeg. Overwrites (retries must be able to rewrite the same key). */
    void putJpeg(String key, byte[] bytes);
}
