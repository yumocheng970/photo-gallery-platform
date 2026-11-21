package com.photogallery.gallery.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.photogallery.gallery.photo.Photo;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class S3KeyFactoryTest {

    private final UUID album = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final UUID photo = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private final UUID upload = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Test
    void originalKeyHasExtensionIndependentLayoutUnderOriginalsPrefix() {
        assertThat(S3KeyFactory.originalKey(album, photo, upload))
                .isEqualTo("originals/" + album + "/" + photo + "/" + upload + "/source");
    }

    @Test
    void processedKeysAreDeterministicAndUnderProcessedPrefix() {
        assertThat(S3KeyFactory.previewKey(album, photo, upload))
                .isEqualTo("processed/" + album + "/" + photo + "/" + upload + "/preview.jpg")
                .isEqualTo(S3KeyFactory.previewKey(album, photo, upload));
        assertThat(S3KeyFactory.watermarkedKey(album, photo, upload))
                .isEqualTo("processed/" + album + "/" + photo + "/" + upload + "/watermarked.jpg");
    }

    @Test
    void nullIdsAreRejected() {
        assertThatNullPointerException().isThrownBy(() -> S3KeyFactory.originalKey(null, photo, upload));
    }

    @Test
    void clientFilenameNeverReachesTheKeyAndEachAttemptGetsAFreshKey() {
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            Photo p = Photo.newPending(album, "../../etc/passwd.jpg", "image/jpeg", 10, Instant.now());
            assertThat(p.getOriginalKey()).doesNotContain("passwd").doesNotContain("..").startsWith("originals/" + album + "/");
            keys.add(p.getOriginalKey());
        }
        assertThat(keys).hasSize(100);
    }
}
