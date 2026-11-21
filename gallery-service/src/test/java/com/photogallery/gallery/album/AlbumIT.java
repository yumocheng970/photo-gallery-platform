package com.photogallery.gallery.album;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.photogallery.gallery.support.IntegrationTestBase;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AlbumIT extends IntegrationTestBase {

    @Test
    void photographerCreatesAndReadsDraftAlbum() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        mvc.perform(jsonBody(auth(post("/api/albums"), alice), Map.of("title", "  Wedding  ")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Wedding"))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.photoCount").value(0));

        UUID albumId = createAlbum(alice, "Portraits");
        mvc.perform(auth(get("/api/albums/{id}", albumId), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(albumId.toString()))
                .andExpect(jsonPath("$.status").value("DRAFT"));
    }

    @Test
    void otherPhotographerAndUngrantedClientGet404NotForbidden() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "Private");

        mvc.perform(auth(get("/api/albums/{id}", albumId), bob))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(auth(get("/api/albums/{id}", albumId), carol)).andExpect(status().isNotFound());
        // Indistinguishable from an album that does not exist.
        mvc.perform(auth(get("/api/albums/{id}", UUID.randomUUID()), bob)).andExpect(status().isNotFound());
    }

    @Test
    void ownerGrantsClientAccessIdempotently() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        String dave = userToken("dave", "CLIENT");
        UUID albumId = createAlbum(alice, "Shared");

        for (int i = 0; i < 2; i++) {
            mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), alice), Map.of("clientUsername", "carol")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.clientUsername").value("carol"));
        }
        mvc.perform(auth(get("/api/albums/{id}", albumId), carol)).andExpect(status().isOk());
        mvc.perform(auth(get("/api/albums/{id}", albumId), dave)).andExpect(status().isNotFound());
    }

    @Test
    void revokedGrantNoLongerGivesAccessAndRegrantRestoresIt() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "Shared");
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), alice), Map.of("clientUsername", "carol")))
                .andExpect(status().isOk());

        jdbc.update("UPDATE album_access SET revoked_at = now() WHERE album_id = ?", albumId); // no revoke endpoint yet
        mvc.perform(auth(get("/api/albums/{id}", albumId), carol)).andExpect(status().isNotFound());

        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), alice), Map.of("clientUsername", "carol")))
                .andExpect(status().isOk());
        mvc.perform(auth(get("/api/albums/{id}", albumId), carol)).andExpect(status().isOk());
    }

    @Test
    void grantRulesAreEnforced() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        String bob = userToken("bob", "PHOTOGRAPHER");
        String carol = userToken("carol", "CLIENT");
        UUID albumId = createAlbum(alice, "Shared");

        // Only CLIENT users can be granted.
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), alice), Map.of("clientUsername", "bob")))
                .andExpect(status().isNotFound());
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), alice), Map.of("clientUsername", "ghost")))
                .andExpect(status().isNotFound());
        // Non-owner photographer cannot grant.
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), bob), Map.of("clientUsername", "carol")))
                .andExpect(status().isNotFound());
        // A client cannot grant (role check).
        mvc.perform(jsonBody(auth(post("/api/albums/{id}/access", albumId), carol), Map.of("clientUsername", "carol")))
                .andExpect(status().isForbidden());
        // Nothing was granted by any of the above.
        mvc.perform(auth(get("/api/albums/{id}", albumId), carol)).andExpect(status().isNotFound());
    }

    @Test
    void invalidInputGivesConsistentProblemJson() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        mvc.perform(jsonBody(auth(post("/api/albums"), alice), Map.of("title", " ")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("title"));
        mvc.perform(auth(get("/api/albums/{id}", "not-a-uuid"), alice))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
        mvc.perform(auth(post("/api/albums"), alice).contentType("application/json").content("{broken"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }
}
