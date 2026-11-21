package com.photogallery.gallery.error;

/** Request conflicts with current state (409). {@code retryable} tells clients whether redoing it may succeed. */
public class ConflictException extends RuntimeException {

    private final String code;
    private final boolean retryable;

    public ConflictException(String code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    public ConflictException(String code, String message) {
        this(code, message, false);
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }
}
