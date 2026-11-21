package com.photogallery.gallery.album;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AlbumTest {

    private final UUID owner = UUID.randomUUID();

    @Test
    void newAlbumIsEditableDraft() {
        Album a = Album.newDraft(owner, "Wedding", Instant.now());
        assertThat(a.getStatus()).isEqualTo(AlbumStatus.DRAFT);
        assertThat(a.getStatus().isEditable()).isTrue();
        assertThat(a.isOwnedBy(owner)).isTrue();
        assertThat(a.isOwnedBy(UUID.randomUUID())).isFalse();
        assertThat(a.isNew()).isTrue();
    }

    @Test
    void freezeMovesDraftToFinalizingAndRecordsCount() {
        Album a = Album.newDraft(owner, "Wedding", Instant.now());
        Instant ts = Instant.parse("2026-11-20T12:00:00Z");
        a.freeze(3, ts);
        assertThat(a.getStatus()).isEqualTo(AlbumStatus.FINALIZING);
        assertThat(a.getExpectedPhotoCount()).isEqualTo(3);
        assertThat(a.getFinalizedAt()).isEqualTo(ts);
        assertThat(a.getStatus().isEditable()).isFalse();
    }

    @Test
    void freezeRequiresAtLeastOnePhoto() {
        Album a = Album.newDraft(owner, "Empty", Instant.now());
        assertThatIllegalArgumentException().isThrownBy(() -> a.freeze(0, Instant.now()));
        assertThat(a.getStatus()).isEqualTo(AlbumStatus.DRAFT);
    }

    @Test
    void cannotFinalizeTwice() {
        Album a = Album.newDraft(owner, "Wedding", Instant.now());
        a.freeze(1, Instant.now());
        assertThatIllegalStateException().isThrownBy(() -> a.freeze(1, Instant.now()));
        assertThat(AlbumStatus.FINALIZING.canFinalize()).isFalse();
        assertThat(AlbumStatus.READY.canFinalize()).isFalse();
    }
}
