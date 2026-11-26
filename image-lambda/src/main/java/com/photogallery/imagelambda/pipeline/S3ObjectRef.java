package com.photogallery.imagelambda.pipeline;

/**
 * One record from an S3 notification, already reduced to what the function needs.
 *
 * @param key the URL-DECODED object key (S3 event keys arrive URL-encoded, with '+' for spaces)
 */
public record S3ObjectRef(String eventName, String bucket, String key) {

    public boolean isObjectCreated() {
        return eventName != null && eventName.startsWith("ObjectCreated:");
    }
}
