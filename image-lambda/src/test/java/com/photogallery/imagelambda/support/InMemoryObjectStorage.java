package com.photogallery.imagelambda.support;

import com.photogallery.imagelambda.key.ProcessedKeys;
import com.photogallery.imagelambda.storage.ObjectStorage;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fake S3 bucket. Appends every call to a shared, ordered operation log (so tests can assert "publish happened after
 * both puts"), and can inject one-shot transient failures per key, like a 5xx that succeeds on retry.
 */
public class InMemoryObjectStorage implements ObjectStorage {

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final Map<String, Integer> putFailuresRemaining = new HashMap<>();
    private final Map<String, Long> headSizeOverride = new HashMap<>();
    private final List<String> ops;

    public InMemoryObjectStorage(List<String> ops) {
        this.ops = ops;
    }

    public void putOriginal(String key, byte[] bytes) {
        objects.put(key, bytes);
    }

    public Optional<byte[]> get(String key) {
        return Optional.ofNullable(objects.get(key));
    }

    public Map<String, byte[]> objects() {
        return objects;
    }

    /** The next {@code times} puts to {@code key} throw, then puts succeed again. */
    public void failPuts(String key, int times) {
        putFailuresRemaining.put(key, times);
    }

    /** Make HeadObject report a different size than the body (e.g. a lying/raced HeadObject). */
    public void reportHeadSize(String key, long size) {
        headSizeOverride.put(key, size);
    }

    @Override
    public Optional<Long> sizeOf(String key) {
        ops.add("head " + key);
        byte[] b = objects.get(key);
        if (b == null) {
            return Optional.empty();
        }
        return Optional.of(headSizeOverride.getOrDefault(key, (long) b.length));
    }

    @Override
    public Optional<byte[]> readAtMost(String key, long limit) {
        ops.add("get " + key);
        byte[] b = objects.get(key);
        if (b == null) {
            return Optional.empty();
        }
        return Optional.of(Arrays.copyOf(b, (int) Math.min(b.length, limit + 1)));
    }

    @Override
    public void putJpeg(String key, byte[] bytes) {
        ProcessedKeys.requireProcessedPrefix(key);
        int remaining = putFailuresRemaining.getOrDefault(key, 0);
        if (remaining > 0) {
            putFailuresRemaining.put(key, remaining - 1);
            ops.add("put-FAILED " + key);
            throw new IllegalStateException("Injected transient S3 failure for " + key);
        }
        ops.add("put " + key);
        objects.put(key, bytes);
    }
}
