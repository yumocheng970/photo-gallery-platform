package com.photogallery.gallery.photo;

import static com.photogallery.gallery.photo.PhotoStatus.PENDING_UPLOAD;
import static com.photogallery.gallery.photo.PhotoStatus.PROCESSED;
import static com.photogallery.gallery.photo.PhotoStatus.UPLOADED;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PhotoStatusTest {

    @Test
    void forwardTransitionsAreAllowed() {
        assertThat(PENDING_UPLOAD.canAdvanceTo(UPLOADED)).isTrue();
        assertThat(PENDING_UPLOAD.canAdvanceTo(PROCESSED)).isTrue(); // /complete skipped
        assertThat(UPLOADED.canAdvanceTo(PROCESSED)).isTrue();
    }

    @Test
    void statesNeverRegressOrRepeat() {
        assertThat(PROCESSED.canAdvanceTo(UPLOADED)).isFalse();
        assertThat(PROCESSED.canAdvanceTo(PENDING_UPLOAD)).isFalse();
        assertThat(UPLOADED.canAdvanceTo(PENDING_UPLOAD)).isFalse();
        for (PhotoStatus s : PhotoStatus.values()) {
            assertThat(s.canAdvanceTo(s)).as("%s -> %s", s, s).isFalse();
        }
    }

    @Test
    void markUploadedIsConditionalAndIdempotent() {
        Photo p = Photo.newPending(UUID.randomUUID(), "a.jpg", "image/jpeg", 10, Instant.now());
        assertThat(p.markUploaded(Instant.now())).isTrue();
        assertThat(p.getStatus()).isEqualTo(UPLOADED);
        assertThat(p.getUploadedAt()).isNotNull();
        assertThat(p.markUploaded(Instant.now())).isFalse();
        assertThat(p.getStatus()).isEqualTo(UPLOADED);
    }
}
