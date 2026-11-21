package com.photogallery.gallery.access;

import java.time.Instant;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface AlbumAccessRepository extends JpaRepository<AlbumAccess, AlbumAccessId> {

    @Query("select count(a) > 0 from AlbumAccess a "
            + "where a.id.albumId = :albumId and a.id.clientId = :clientId and a.revokedAt is null")
    boolean hasActiveGrant(UUID albumId, UUID clientId);

    /**
     * Idempotent grant: inserts, or re-activates a revoked grant. ON CONFLICT instead of
     * insert-and-catch, because a unique violation would abort the whole Postgres transaction.
     */
    @Modifying
    @Query(value = """
            INSERT INTO album_access (album_id, client_id, granted_at, revoked_at)
            VALUES (:albumId, :clientId, :now, NULL)
            ON CONFLICT (album_id, client_id) DO UPDATE
               SET granted_at = CASE WHEN album_access.revoked_at IS NULL THEN album_access.granted_at ELSE :now END,
                   revoked_at = NULL
            """, nativeQuery = true)
    void upsertActiveGrant(UUID albumId, UUID clientId, Instant now);
}
