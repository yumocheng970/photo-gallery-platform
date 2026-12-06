package com.photogallery.gallery.photo;

import static com.photogallery.gallery.photo.PhotoStatus.FAILED;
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
    void exhaustiveTransitionTable() {
        for (PhotoStatus from : PhotoStatus.values()) {
            for (PhotoStatus to : PhotoStatus.values()) {
                boolean expected = switch (from) {
                    case PENDING_UPLOAD -> to == UPLOADED || to == PROCESSED || to == FAILED;
                    case UPLOADED -> to == PROCESSED || to == FAILED;
                    case PROCESSED, FAILED -> false;
                };
                assertThat(from.canAdvanceTo(to)).as("%s -> %s", from, to).isEqualTo(expected);
            }
        }
        assertThat(PROCESSED.isTerminal()).isTrue();
        assertThat(FAILED.isTerminal()).isTrue();
        assertThat(UPLOADED.isTerminal()).isFalse();
    }

    @Test
    void processedAndFailedAreMutuallyExclusiveTerminals() {
        Photo p = Photo.newPending(UUID.randomUUID(), "a.jpg", "image/jpeg", 10, Instant.now());
        assertThat(p.markFailed("DECODE_FAILED", Instant.now())).isTrue();
        assertThat(p.markProcessed("processed/x/preview.jpg", "processed/x/watermarked.jpg", Instant.now())).isFalse();
        assertThat(p.markUploaded(Instant.now())).isFalse();
        assertThat(p.getStatus()).isEqualTo(FAILED);
        assertThat(p.getFailureReason()).isEqualTo("DECODE_FAILED");

        Photo q = Photo.newPending(UUID.randomUUID(), "b.jpg", "image/jpeg", 10, Instant.now());
        assertThat(q.markProcessed("processed/y/preview.jpg", "processed/y/watermarked.jpg", Instant.now())).isTrue();
        assertThat(q.markFailed("DECODE_FAILED", Instant.now())).isFalse();
        assertThat(q.markUploaded(Instant.now())).isFalse(); // late /complete never regresses
        assertThat(q.getStatus()).isEqualTo(PROCESSED);
        assertThat(q.getFailureReason()).isNull();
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
