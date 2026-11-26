package com.photogallery.imagelambda.pipeline;

import java.util.List;

/** Per-batch tally. {@code failedKeys} are records that failed transiently and need the invocation retried. */
public record BatchResult(int processed, int rejected, int skipped, List<String> failedKeys) {

    public BatchResult {
        failedKeys = List.copyOf(failedKeys);
    }

    public boolean needsRetry() {
        return !failedKeys.isEmpty();
    }
}
