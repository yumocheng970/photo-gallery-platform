package com.photogallery.gallery.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.photogallery.gallery.storage.S3KeyFactory;
import com.photogallery.gallery.support.IntegrationTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

/**
 * Presigned PUT behaviour against LocalStack 4.14.0 with SigV4 validation enabled.
 * What is verified here is the emulator's behaviour; real AWS S3 must be re-verified in the cloud phase.
 */
class UploadIT extends IntegrationTestBase {

    @Test
    void presignedPutUploadsDirectlyToTheUniqueOriginalKey() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        byte[] bytes = fakeJpeg(2048);

        JsonNode resp = requestUpload(alice, albumId, bytes);
        UUID photoId = UUID.fromString(resp.get("photoId").asText());
        UUID uploadId = UUID.fromString(resp.get("uploadId").asText());
        String expectedKey = S3KeyFactory.originalKey(albumId, photoId, uploadId);

        assertThat(resp.get("status").asText()).isEqualTo("PENDING_UPLOAD");
        assertThat(resp.at("/upload/method").asText()).isEqualTo("PUT");
        assertThat(resp.at("/upload/url").asText()).contains(expectedKey).contains("X-Amz-Signature=");
        assertThat(resp.at("/upload/headers/if-none-match").asText()).isEqualTo("*");
        assertThat(resp.at("/upload/headers/content-type").asText()).isEqualTo("image/jpeg");

        assertThat(putToPresignedUrl(resp.get("upload"), bytes, null)).isEqualTo(200);

        try (S3Client s3 = adminS3()) {
            ResponseBytes<GetObjectResponse> stored = s3.getObjectAsBytes(b -> b.bucket(BUCKET).key(expectedKey));
            assertThat(stored.asByteArray()).isEqualTo(bytes);
        }
        assertThat(photoStatus(photoId)).isEqualTo("PENDING_UPLOAD"); // nothing trusts the PUT by itself
    }

    @Test
    void secondPutToSameUrlIsRejectedByConditionalWrite() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        byte[] bytes = fakeJpeg(1024);
        JsonNode upload = requestUpload(alice, albumId, bytes).get("upload");

        assertThat(putToPresignedUrl(upload, bytes, null)).isEqualTo(200);
        assertThat(putToPresignedUrl(upload, fakeJpeg(1024), null)).as("overwrite via leaked URL").isEqualTo(412);
    }

    @Test
    void droppingTheSignedIfNoneMatchHeaderBreaksTheSignature() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        byte[] bytes = fakeJpeg(1024);
        JsonNode upload = requestUpload(alice, albumId, bytes).get("upload");

        assertThat(putToPresignedUrl(upload, bytes, "If-None-Match")).isEqualTo(403);
    }

    @Test
    void bodyLargerThanDeclaredSizeIsRejected() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        JsonNode upload = requestUpload(alice, albumId, fakeJpeg(1024)).get("upload");

        assertThat(putToPresignedUrl(upload, fakeJpeg(4096), null)).isEqualTo(403);
    }

    @Test
    void declaredMetadataIsValidatedBeforeSigning() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");

        MvcResult gif = requestUploadRaw(alice, albumId, "image/gif", 100);
        assertThat(gif.getResponse().getStatus()).isEqualTo(400);
        jsonPath("$.code").value("UNSUPPORTED_CONTENT_TYPE").match(gif);

        MvcResult big = requestUploadRaw(alice, albumId, "image/jpeg", 1048577); // test max is 1 MiB
        assertThat(big.getResponse().getStatus()).isEqualTo(400);
        jsonPath("$.code").value("FILE_TOO_LARGE").match(big);

        assertThat(photoCount(albumId)).isZero();
    }

    @Test
    void onlyTheOwningPhotographerCanRequestUploads() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "A");

        assertThat(requestUploadRaw(bob, albumId, "image/jpeg", 10).getResponse().getStatus()).isEqualTo(404);
        assertThat(requestUploadRaw(carol, albumId, "image/jpeg", 10).getResponse().getStatus()).isEqualTo(403);
        assertThat(requestUploadRaw(alice, UUID.randomUUID(), "image/jpeg", 10).getResponse().getStatus()).isEqualTo(404);
        assertThat(photoCount(albumId)).isZero();
    }

    @Test
    void uploadsAreRefusedOnceTheAlbumIsNoLongerDraft() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice)).andExpect(status().isOk());

        MvcResult r = requestUploadRaw(alice, albumId, "image/jpeg", 10);
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        jsonPath("$.code").value("ALBUM_NOT_DRAFT").match(r);
        assertThat(photoCount(albumId)).isEqualTo(1);
    }
}
