package com.photogallery.notification;

/** A record that can never be delivered (malformed, wrong type/version): dead-lettered without retries. */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
