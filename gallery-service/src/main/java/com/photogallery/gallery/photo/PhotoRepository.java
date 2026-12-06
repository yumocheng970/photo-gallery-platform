package com.photogallery.gallery.photo;

import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PhotoRepository extends JpaRepository<Photo, UUID> {

    List<Photo> findByAlbumIdOrderByCreatedAtAscIdAsc(UUID albumId);

    Page<Photo> findByAlbumId(UUID albumId, Pageable pageable);

    Page<Photo> findByAlbumIdAndStatus(UUID albumId, PhotoStatus status, Pageable pageable);

    long countByAlbumId(UUID albumId);

    long countByAlbumIdAndStatus(UUID albumId, PhotoStatus status);
}
