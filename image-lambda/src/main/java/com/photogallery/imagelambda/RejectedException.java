package com.photogallery.imagelambda;

/** A permanent, non-retryable problem with one object. Checked, so callers must decide what to do with it. */
public class RejectedException extends Exception {

    private final RejectionReason reason;

    public RejectedException(RejectionReason reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    public RejectedException(RejectionReason reason, String detail, Throwable cause) {
        super(detail, cause);
        this.reason = reason;
    }

    public RejectionReason reason() {
        return reason;
    }
}
