package com.photogallery.gallery.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.photogallery.gallery.support.IntegrationTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;

/** POST /api/photos/{id}/complete and DELETE /api/photos/{id}. */
class PhotoLifecycleIT extends IntegrationTestBase {

    @Test
    void completeWithoutUploadedObjectIsRetryable409AndChangesNothing() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        UUID photoId = UUID.fromString(requestUpload(alice, albumId, fakeJpeg(100)).get("photoId").asText());

        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OBJECT_NOT_UPLOADED"))
                .andExpect(jsonPath("$.retryable").value(true));
        assertThat(photoStatus(photoId)).isEqualTo("PENDING_UPLOAD");
    }

    @Test
    void completeVerifiesObjectThenAdvancesIdempotently() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        UUID photoId = uploadPhoto(alice, albumId, fakeJpeg(500));

        for (int i = 0; i < 2; i++) {
            mvc.perform(auth(post("/api/photos/{id}/complete", photoId), alice))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UPLOADED"));
        }
        assertThat(photoStatus(photoId)).isEqualTo("UPLOADED");
    }

    @Test
    void lateCompleteNeverRegressesProcessed() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        UUID photoId = uploadPhoto(alice, albumId, fakeJpeg(500));
        markProcessed(photoId); // processing finished before the browser's /complete arrived

        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"));
        assertThat(photoStatus(photoId)).isEqualTo("PROCESSED");
    }

    @Test
    void objectThatDiffersFromDeclarationIsRejected() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        JsonNode upload = requestUpload(alice, albumId, fakeJpeg(500));
        UUID photoId = UUID.fromString(upload.get("photoId").asText());
        String key = jdbc.queryForObject("SELECT original_key FROM photos WHERE id = ?", String.class, photoId);
        // Bypass the presigned URL (as an admin could) to plant an object of the wrong size.
        try (S3Client s3 = adminS3()) {
            s3.putObject(b -> b.bucket(BUCKET).key(key).contentType("image/jpeg"),
                    software.amazon.awssdk.core.sync.RequestBody.fromBytes(fakeJpeg(10)));
        }

        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SIZE_MISMATCH"));
        assertThat(photoStatus(photoId)).isEqualTo("PENDING_UPLOAD");
    }

    @Test
    void onlyOwnerCanComplete() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "A");
        UUID photoId = uploadPhoto(alice, albumId, fakeJpeg(100));

        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), bob)).andExpect(status().isNotFound());
        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), carol)).andExpect(status().isForbidden());
        assertThat(photoStatus(photoId)).isEqualTo("PENDING_UPLOAD");
    }

    @Test
    void deleteRemovesAbandonedPendingUploadSoFinalizeIsUnblocked() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        UUID abandoned = UUID.fromString(requestUpload(alice, albumId, fakeJpeg(100)).get("photoId").asText());

        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PHOTOS_NOT_UPLOADED"));

        mvc.perform(auth(delete("/api/photos/{id}", abandoned), alice)).andExpect(status().isNoContent());
        assertThat(photoCount(albumId)).isEqualTo(1);

        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expectedPhotoCount").value(1));
    }

    @Test
    void deleteIsLimitedToPendingPhotosInDraftAlbumsOfTheOwner() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "A");
        UUID uploaded = uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(auth(post("/api/photos/{id}/complete", uploaded), alice)).andExpect(status().isOk());
        UUID pending = UUID.fromString(requestUpload(alice, albumId, fakeJpeg(100)).get("photoId").asText());

        mvc.perform(auth(delete("/api/photos/{id}", uploaded), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PHOTO_NOT_DELETABLE"));
        mvc.perform(auth(delete("/api/photos/{id}", pending), bob)).andExpect(status().isNotFound());
        mvc.perform(auth(delete("/api/photos/{id}", pending), carol)).andExpect(status().isForbidden());
        mvc.perform(auth(delete("/api/photos/{id}", UUID.randomUUID()), alice)).andExpect(status().isNotFound());
        assertThat(photoCount(albumId)).isEqualTo(2);

        // Once frozen, nothing can be removed, even a pending photo.
        jdbc.update("UPDATE albums SET status = 'FINALIZING', expected_photo_count = 2, finalized_at = now() WHERE id = ?", albumId);
        mvc.perform(auth(delete("/api/photos/{id}", pending), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALBUM_NOT_DRAFT"));
        assertThat(photoCount(albumId)).isEqualTo(2);
    }
}
