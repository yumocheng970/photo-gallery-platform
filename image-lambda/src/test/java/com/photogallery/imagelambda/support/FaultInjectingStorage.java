package com.photogallery.imagelambda.support;

import com.photogallery.imagelambda.storage.ObjectStorage;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Wraps the REAL S3 storage and fails the next N puts to chosen keys, like a transient S3 503. */
public class FaultInjectingStorage implements ObjectStorage {

    private final ObjectStorage delegate;
    private final Map<String, Integer> putFailuresRemaining = new HashMap<>();

    public FaultInjectingStorage(ObjectStorage delegate) {
        this.delegate = delegate;
    }

    public void failPuts(String key, int times) {
        putFailuresRemaining.put(key, times);
    }

    @Override
    public Optional<Long> sizeOf(String key) {
        return delegate.sizeOf(key);
    }

    @Override
    public Optional<byte[]> readAtMost(String key, long limit) {
        return delegate.readAtMost(key, limit);
    }

    @Override
    public void putJpeg(String key, byte[] bytes) {
        int remaining = putFailuresRemaining.getOrDefault(key, 0);
        if (remaining > 0) {
            putFailuresRemaining.put(key, remaining - 1);
            throw new IllegalStateException("Injected transient S3 failure for " + key);
        }
        delegate.putJpeg(key, bytes);
    }
}
