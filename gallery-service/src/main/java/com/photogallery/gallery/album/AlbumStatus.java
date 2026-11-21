package com.photogallery.gallery.album;

/** DRAFT -> FINALIZING -> READY. Forward only; READY is decided in Phase 3 from validated photo.processed events. */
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
