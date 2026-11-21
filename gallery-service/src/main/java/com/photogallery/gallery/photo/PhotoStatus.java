package com.photogallery.gallery.photo;

/**
 * PENDING_UPLOAD -> UPLOADED -> PROCESSED, plus PENDING_UPLOAD -> PROCESSED when /complete is skipped.
 * Declaration order is the progress order; a state may only move strictly forward, so a late /complete
 * can never turn PROCESSED back into UPLOADED.
 */
public enum PhotoStatus {
    PENDING_UPLOAD,
    UPLOADED,
    PROCESSED;

    public boolean canAdvanceTo(PhotoStatus target) {
        return target.ordinal() > this.ordinal();
    }
}
