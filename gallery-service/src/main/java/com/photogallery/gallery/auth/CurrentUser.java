package com.photogallery.gallery.auth;

import com.photogallery.gallery.user.Role;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

/** Identity taken from a verified JWT. Never built from client-supplied IDs in request bodies. */
public record CurrentUser(UUID id, String username, Role role) {

    public static CurrentUser from(Jwt jwt) {
        return new CurrentUser(
                UUID.fromString(jwt.getSubject()),
                jwt.getClaimAsString(JwtIssuer.CLAIM_USERNAME),
                Role.valueOf(jwt.getClaimAsString(JwtIssuer.CLAIM_ROLE)));
    }

    public boolean isPhotographer() {
        return role == Role.PHOTOGRAPHER;
    }
}
