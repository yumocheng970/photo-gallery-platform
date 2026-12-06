package com.photogallery.gallery.photo;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Photo lifecycle as an explicit transition table (not declaration order):
 * <pre>
 *   PENDING_UPLOAD -> UPLOADED | PROCESSED | FAILED
 *   UPLOADED       -> PROCESSED | FAILED
 *   PROCESSED, FAILED: terminal, and mutually exclusive for one upload attempt
 * </pre>
 * So a late /complete never turns PROCESSED back into UPLOADED, and PROCESSED/FAILED never replace each other.
 */
public enum PhotoStatus {
    PENDING_UPLOAD,
    UPLOADED,
    PROCESSED,
    FAILED;

    private static final Map<PhotoStatus, Set<PhotoStatus>> NEXT = Map.of(
            PENDING_UPLOAD, EnumSet.of(UPLOADED, PROCESSED, FAILED),
            UPLOADED, EnumSet.of(PROCESSED, FAILED),
            PROCESSED, EnumSet.noneOf(PhotoStatus.class),
            FAILED, EnumSet.noneOf(PhotoStatus.class));

    public boolean canAdvanceTo(PhotoStatus target) {
        return NEXT.get(this).contains(target);
    }

    public boolean isTerminal() {
        return NEXT.get(this).isEmpty();
    }
}
