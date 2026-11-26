package com.photogallery.imagelambda.pipeline;

/** Result of one record that did NOT fail transiently (transient failures are exceptions). */
public enum Outcome {
    /** Both outputs written, then the event was published. */
    PROCESSED,
    /** Permanent problem: logged as {@code photo.rejected}, acknowledged, no outputs, no event. */
    REJECTED,
    /** Not an ObjectCreated record; nothing to do. */
    SKIPPED
}
