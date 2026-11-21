package com.photogallery.gallery.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.photogallery.gallery.support.IntegrationTestBase;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

/** GET /api/albums/{id}/photos and GET /api/photos/{id}/status authorization and URL exposure. */
class PhotoQueryIT extends IntegrationTestBase {

    private void grant(String ownerToken, UUID albumId, String client) throws Exception {
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), ownerToken), Map.of("clientUsername", client)))
                .andExpect(status().isOk());
    }

    @Test
    void ownerSeesAllPhotosAndAWorkingOwnerOnlyOriginalUrl() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        byte[] bytes = fakeJpeg(300);
        UUID uploaded = uploadPhoto(alice, albumId, bytes);
        mvc.perform(auth(post("/api/photos/{id}/complete", uploaded), alice)).andExpect(status().isOk());
        requestUpload(alice, albumId, fakeJpeg(10)); // still pending

        MvcResult r = mvc.perform(auth(get("/api/albums/{id}/photos", albumId), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2))
                .andReturn();
        JsonNode items = body(r).get("items");
        JsonNode first = items.get(0);
        assertThat(first.get("status").asText()).isEqualTo("UPLOADED");
        assertThat(first.get("originalUrl").asText()).contains("/originals/");
        assertThat(items.get(1).has("originalUrl")).as("no URL for a pending upload").isFalse();
        assertThat(r.getResponse().getContentAsString()).doesNotContain("original_key").doesNotContain("\"originalKey\"");

        // The presigned GET actually works against signature-validating LocalStack.
        HttpResponse<byte[]> download = HTTP.send(
                HttpRequest.newBuilder(URI.create(first.get("originalUrl").asText())).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(download.body()).isEqualTo(bytes);
    }

    @Test
    void clientSeesNothingUntilAlbumIsReady() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "A");
        UUID photo = uploadPhoto(alice, albumId, fakeJpeg(100));
        markProcessed(photo);
        grant(alice, albumId, "carol");

        mvc.perform(auth(get("/api/albums/{id}/photos", albumId), carol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalItems").value(0));
        mvc.perform(auth(get("/api/photos/{id}/status", photo), carol)).andExpect(status().isNotFound());
    }

    @Test
    void clientOfReadyAlbumGetsOnlyWatermarkedDerivativesNeverOriginals() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "A");
        UUID p1 = uploadPhoto(alice, albumId, fakeJpeg(100));
        UUID p2 = uploadPhoto(alice, albumId, fakeJpeg(100));
        markProcessed(p1);
        markProcessed(p2);
        markAlbumReady(albumId);
        grant(alice, albumId, "carol");

        MvcResult r = mvc.perform(auth(get("/api/albums/{id}/photos", albumId), carol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2))
                .andReturn();
        String raw = r.getResponse().getContentAsString();
        assertThat(raw).doesNotContain("originals/").doesNotContain("originalUrl").doesNotContain("originalFilename");
        for (JsonNode item : body(r).get("items")) {
            assertThat(item.get("previewUrl").asText()).contains("/processed/").contains("preview.jpg");
            assertThat(item.get("watermarkedUrl").asText()).contains("/processed/").contains("watermarked.jpg");
        }

        mvc.perform(auth(get("/api/photos/{id}/status", p1), carol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"));
    }

    @Test
    void ungrantedClientAndOtherPhotographerCannotListOrPoll() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String dave = userToken("dave", "CLIENT");
        UUID albumId = createAlbum(alice, "A");
        UUID photo = uploadPhoto(alice, albumId, fakeJpeg(100));
        markProcessed(photo);
        markAlbumReady(albumId);

        for (String token : new String[] {bob, dave}) {
            mvc.perform(auth(get("/api/albums/{id}/photos", albumId), token)).andExpect(status().isNotFound());
            mvc.perform(auth(get("/api/photos/{id}/status", photo), token)).andExpect(status().isNotFound());
        }
        mvc.perform(get("/api/albums/{id}/photos", albumId)).andExpect(status().isUnauthorized());
    }

    @Test
    void paginationIsStableAndBounded() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        for (int i = 0; i < 5; i++) {
            requestUpload(alice, albumId, fakeJpeg(10));
        }
        Set<String> seen = new HashSet<>();
        for (int page = 0; page < 3; page++) {
            MvcResult r = mvc.perform(auth(get("/api/albums/{id}/photos", albumId).param("page", "" + page).param("size", "2"), alice))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalItems").value(5))
                    .andReturn();
            body(r).get("items").forEach(item -> seen.add(item.get("id").asText()));
        }
        assertThat(seen).hasSize(5);

        mvc.perform(auth(get("/api/albums/{id}/photos", albumId).param("size", "101"), alice))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(auth(get("/api/albums/{id}/photos", albumId).param("page", "-1"), alice))
                .andExpect(status().isBadRequest());
    }

    @Test
    void ownerCanPollStatus() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");
        UUID photo = UUID.fromString(requestUpload(alice, albumId, fakeJpeg(10)).get("photoId").asText());
        mvc.perform(auth(get("/api/photos/{id}/status", photo), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_UPLOAD"))
                .andExpect(jsonPath("$.albumId").value(albumId.toString()));
    }
}
