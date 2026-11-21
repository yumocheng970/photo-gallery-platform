package com.photogallery.gallery.error;

/**
 * Resource missing OR the caller may not know it exists. Authorization failures on a specific album/photo
 * deliberately map here (404) so callers cannot probe for other users' resource IDs.
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
