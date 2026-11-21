package com.photogallery.gallery.storage;

/** Result of a HeadObject: what S3 actually holds, as opposed to what the client declared. */
public record StoredObject(long sizeBytes, String contentType) {}
