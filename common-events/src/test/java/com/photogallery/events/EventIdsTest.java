package com.photogallery.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventIdsTest {

    private static final UUID PHOTO = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID UPLOAD = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    void sameInputsAlwaysGiveTheSameId() {
        assertThat(EventIds.stable(PHOTO, UPLOAD, "photo.processed"))
                .isEqualTo(EventIds.stable(PHOTO, UPLOAD, "photo.processed"));
    }

    @Test
    void idIsPinnedSoItCannotDriftBetweenReleases() {
        // If this changes, already-published events would no longer dedupe against new retries.
        assertThat(EventIds.stable(PHOTO, UPLOAD, "photo.processed"))
                .isEqualTo(UUID.nameUUIDFromBytes(
                        "photo-gallery:photo.processed:11111111-1111-1111-1111-111111111111:22222222-2222-2222-2222-222222222222"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    void aNewUploadAttemptGetsADifferentId() {
        UUID otherUpload = UUID.fromString("33333333-3333-3333-3333-333333333333");
        assertThat(EventIds.stable(PHOTO, otherUpload, "photo.processed"))
                .isNotEqualTo(EventIds.stable(PHOTO, UPLOAD, "photo.processed"));
    }

    @Test
    void differentEventTypesGetDifferentIds() {
        assertThat(EventIds.stable(PHOTO, UPLOAD, "photo.rejected"))
                .isNotEqualTo(EventIds.stable(PHOTO, UPLOAD, "photo.processed"));
    }

    @Test
    void rejectsNulls() {
        assertThatNullPointerException().isThrownBy(() -> EventIds.stable(null, UPLOAD, "photo.processed"));
        assertThatNullPointerException().isThrownBy(() -> EventIds.stable(PHOTO, null, "photo.processed"));
        assertThatNullPointerException().isThrownBy(() -> EventIds.stable(PHOTO, UPLOAD, null));
    }
}
