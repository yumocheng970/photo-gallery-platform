package com.photogallery.gallery.photo;

import com.photogallery.gallery.auth.CurrentUser;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/photos")
public class PhotoController {

    private final PhotoLifecycleService lifecycle;
    private final PhotoQueryService queries;

    public PhotoController(PhotoLifecycleService lifecycle, PhotoQueryService queries) {
        this.lifecycle = lifecycle;
        this.queries = queries;
    }

    @PostMapping("/{photoId}/complete")
    @PreAuthorize("hasRole('PHOTOGRAPHER')")
    public PhotoStatusResponse complete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID photoId) {
        return lifecycle.complete(photoId, CurrentUser.from(jwt));
    }

    @GetMapping("/{photoId}/status")
    public PhotoStatusResponse status(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID photoId) {
        return queries.status(photoId, CurrentUser.from(jwt));
    }

    @DeleteMapping("/{photoId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('PHOTOGRAPHER')")
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID photoId) {
        lifecycle.deletePending(photoId, CurrentUser.from(jwt));
    }
}
