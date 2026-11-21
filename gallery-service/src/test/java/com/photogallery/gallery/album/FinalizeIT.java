package com.photogallery.gallery.album;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.ConflictException;
import com.photogallery.gallery.support.IntegrationTestBase;
import com.photogallery.gallery.user.Role;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class FinalizeIT extends IntegrationTestBase {

    @Autowired
    FinalizeService finalizeService;

    @Test
    void emptyAlbumCannotBeFinalized() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALBUM_EMPTY"));
        assertThat(albumStatus(albumId)).isEqualTo("DRAFT");
    }

    @Test
    void missingOriginalBlocksFinalize() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        UUID neverUploaded = UUID.fromString(requestUpload(alice, albumId, fakeJpeg(100)).get("photoId").asText());

        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PHOTOS_NOT_UPLOADED"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(neverUploaded.toString())));
        assertThat(albumStatus(albumId)).isEqualTo("DRAFT");
    }

    @Test
    void finalizeFreezesSetAndCountsVerifiedPendingUploadsAsUploaded() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        UUID completed = uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(auth(post("/api/photos/{id}/complete", completed), alice)).andExpect(status().isOk());
        UUID completeSkipped = uploadPhoto(alice, albumId, fakeJpeg(200)); // browser never called /complete

        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FINALIZING"))
                .andExpect(jsonPath("$.expectedPhotoCount").value(2))
                .andExpect(jsonPath("$.finalizedAt").isNotEmpty());

        assertThat(photoStatus(completed)).isEqualTo("UPLOADED");
        assertThat(photoStatus(completeSkipped)).isEqualTo("UPLOADED");
    }

    @Test
    void finalizeIsNotRepeatable() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice)).andExpect(status().isOk());
        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALBUM_NOT_DRAFT"))
                .andExpect(jsonPath("$.retryable").value(false));
    }

    @Test
    void onlyOwnerCanFinalize() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), alice), java.util.Map.of("clientUsername", "carol")))
                .andExpect(status().isOk());

        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), bob)).andExpect(status().isNotFound());
        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), carol)).andExpect(status().isForbidden());
        assertThat(albumStatus(albumId)).isEqualTo("DRAFT");
    }

    /** Deterministic version of "a photo was added between preflight and commit". */
    @Test
    void photoAddedAfterPreflightCausesRetryableConflict() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID aliceId = jdbc.queryForObject("SELECT id FROM users WHERE username = 'alice'", UUID.class);
        CurrentUser user = new CurrentUser(aliceId, "alice", Role.PHOTOGRAPHER);
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));

        FinalizeService.Snapshot snapshot = finalizeService.preflight(albumId, user);
        requestUpload(alice, albumId, fakeJpeg(100)); // sneaks in after the remote checks

        assertThatThrownBy(() -> finalizeService.commit(albumId, user, snapshot))
                .isInstanceOfSatisfying(ConflictException.class, e -> {
                    assertThat(e.code()).isEqualTo("PHOTO_SET_CHANGED");
                    assertThat(e.retryable()).isTrue();
                });
        assertThat(albumStatus(albumId)).isEqualTo("DRAFT");
    }

    @Test
    void photoDeletedAfterPreflightCausesRetryableConflict() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID aliceId = jdbc.queryForObject("SELECT id FROM users WHERE username = 'alice'", UUID.class);
        CurrentUser user = new CurrentUser(aliceId, "alice", Role.PHOTOGRAPHER);
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        UUID pending = UUID.fromString(requestUpload(alice, albumId, fakeJpeg(100)).get("photoId").asText());
        // Make the pending one pass preflight by planting its object directly.
        String key = jdbc.queryForObject("SELECT original_key FROM photos WHERE id = ?", String.class, pending);
        try (var s3 = adminS3()) {
            s3.putObject(b -> b.bucket(BUCKET).key(key).contentType("image/jpeg"),
                    software.amazon.awssdk.core.sync.RequestBody.fromBytes(fakeJpeg(100)));
        }

        FinalizeService.Snapshot snapshot = finalizeService.preflight(albumId, user);
        mvc.perform(auth(delete("/api/photos/{id}", pending), alice)).andExpect(status().isNoContent());

        assertThatThrownBy(() -> finalizeService.commit(albumId, user, snapshot))
                .isInstanceOfSatisfying(ConflictException.class, e -> assertThat(e.code()).isEqualTo("PHOTO_SET_CHANGED"));
        assertThat(albumStatus(albumId)).isEqualTo("DRAFT");
    }
}
