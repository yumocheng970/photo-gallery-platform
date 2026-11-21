package com.photogallery.gallery.auth;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.photogallery.gallery.support.IntegrationTestBase;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

class AuthIT extends IntegrationTestBase {

    @Test
    void validLoginReturnsBearerToken() throws Exception {
        createUser("alice", "PHOTOGRAPHER");
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", "alice", "password", PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken", notNullValue()))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(3600));
    }

    @Test
    void wrongPasswordAndUnknownUserGetTheSame401() throws Exception {
        createUser("alice", "PHOTOGRAPHER");
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", "alice", "password", "wrong-password")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", "nobody", "password", "wrong-password")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void requestWithoutTokenIs401ProblemJson() throws Exception {
        mvc.perform(get("/api/albums/{id}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", containsString("Bearer")))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void forgedOrGarbageTokenIs401() throws Exception {
        mvc.perform(auth(get("/api/albums/{id}", UUID.randomUUID()), "not-a-jwt"))
                .andExpect(status().isUnauthorized());
        // Well-formed HS256 JWT signed with a different key.
        String forged = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIwMDAwMDAwMC0wMDAwLTAwMDAtMDAwMC0wMDAwMDAwMDAwMDAiLCJyb2xlIjoiUEhPVE9HUkFQSEVSIiwiaXNzIjoicGhvdG8tZ2FsbGVyeSJ9.c2lnbmF0dXJlLW5vdC12YWxpZC1zaWduYXR1cmUtbm90LXZhbGlk";
        mvc.perform(auth(get("/api/albums/{id}", UUID.randomUUID()), forged))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void clientCannotCreateAlbum() throws Exception {
        String carol = userToken("carol", "CLIENT");
        mvc.perform(jsonBody(auth(post("/api/albums"), carol), Map.of("title", "nope")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void healthIsPublic() throws Exception {
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }
}
