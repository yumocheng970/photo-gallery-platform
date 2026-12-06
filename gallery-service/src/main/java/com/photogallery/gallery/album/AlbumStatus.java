package com.photogallery.gallery.album;

/**
 * DRAFT -> FINALIZING -> READY. Forward only. READY is decided from validated photo events in the DB, inside a
 * transaction holding the album row lock (finalize or the photo-event consumer). An album containing a FAILED
 * photo never becomes READY.
 */
public enum AlbumStatus {
    DRAFT,
    FINALIZING,
    READY;

    /** Photos may be added or removed only while the album is a DRAFT. */
    public boolean isEditable() {
        return this == DRAFT;
    }

    public boolean canFinalize() {
        return this == DRAFT;
    }
}
