package com.photogallery.gallery.album;

import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.photo.PhotoPage;
import com.photogallery.gallery.photo.PhotoQueryService;
import com.photogallery.gallery.photo.UploadRequest;
import com.photogallery.gallery.photo.UploadResponse;
import com.photogallery.gallery.photo.UploadService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/albums")
public class AlbumController {

    private final AlbumService albumService;
    private final FinalizeService finalizeService;
    private final UploadService uploadService;
    private final PhotoQueryService photoQueryService;

    public AlbumController(AlbumService albumService, FinalizeService finalizeService,
                           UploadService uploadService, PhotoQueryService photoQueryService) {
        this.albumService = albumService;
        this.finalizeService = finalizeService;
        this.uploadService = uploadService;
        this.photoQueryService = photoQueryService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PHOTOGRAPHER')")
    public AlbumResponse create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateAlbumRequest request) {
        return albumService.create(CurrentUser.from(jwt), request.title());
    }

    @GetMapping("/{albumId}")
    public AlbumResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID albumId) {
        return albumService.get(albumId, CurrentUser.from(jwt));
    }

    @PostMapping("/{albumId}/access")
    @PreAuthorize("hasRole('PHOTOGRAPHER')")
    public AlbumService.AccessGrantResponse grantAccess(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID albumId, @Valid @RequestBody GrantAccessRequest request) {
        return albumService.grantAccess(albumId, CurrentUser.from(jwt), request.clientUsername());
    }

    @PostMapping("/{albumId}/photos/uploads")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PHOTOGRAPHER')")
    public UploadResponse requestUpload(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID albumId, @Valid @RequestBody UploadRequest request) {
        return uploadService.createUpload(albumId, CurrentUser.from(jwt), request);
    }

    @PostMapping("/{albumId}/finalize")
    @PreAuthorize("hasRole('PHOTOGRAPHER')")
    public AlbumResponse finalizeAlbum(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID albumId) {
        return finalizeService.finalizeAlbum(albumId, CurrentUser.from(jwt));
    }

    @GetMapping("/{albumId}/photos")
    public PhotoPage listPhotos(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID albumId,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int size) {
        return photoQueryService.listPhotos(albumId, CurrentUser.from(jwt), page, size);
    }

    public record CreateAlbumRequest(@NotBlank @Size(max = 200) String title) {}

    public record GrantAccessRequest(@NotBlank @Size(max = 64) String clientUsername) {}
}
