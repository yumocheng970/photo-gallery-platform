package com.photogallery.gallery.storage;

import java.time.Instant;
import java.util.Map;

/**
 * @param headers headers that were signed and MUST be sent unchanged with the PUT
 *                (includes {@code If-None-Match: *}; {@code Content-Length} is normally set by the HTTP client)
 */
public record PresignedUpload(String method, String url, Map<String, String> headers, Instant expiresAt) {}
