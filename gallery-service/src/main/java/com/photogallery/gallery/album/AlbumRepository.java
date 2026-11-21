package com.photogallery.gallery.album;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface AlbumRepository extends JpaRepository<Album, UUID> {

    /**
     * Takes the album row lock ({@code SELECT ... FOR UPDATE}). Every transaction that adds/removes photos,
     * advances photo state or decides READY calls this FIRST, before touching photo/dedupe/outbox rows.
     * Must be the first read of this album in the transaction (a cached entity would not be refreshed).
     * Native SQL so the lock mode is exactly FOR UPDATE, not a dialect-chosen variant.
     */
    @Query(value = "SELECT * FROM albums WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<Album> findByIdForUpdate(UUID id);
}
