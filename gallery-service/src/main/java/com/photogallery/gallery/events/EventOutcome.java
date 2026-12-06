package com.photogallery.gallery.events;

/** What applying one photo event did. Every outcome is acknowledged (offset committed after the DB commit). */
public enum EventOutcome {
    /** Photo state advanced (and the album may have become READY). */
    APPLIED,
    /** Same eventId was applied before: no-op. */
    DUPLICATE,
    /** Album or photo unknown, deleted, or the event is for an older upload attempt: no-op (spec §3.4). */
    DISCARDED,
    /** Photo already holds the other terminal result (PROCESSED vs FAILED): no-op, logged with diagnostics. */
    CONFLICT
}
