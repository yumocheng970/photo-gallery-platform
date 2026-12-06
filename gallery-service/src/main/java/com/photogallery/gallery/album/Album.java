package com.photogallery.gallery.album;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "albums")
public class Album implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    @Column(nullable = false, length = 200)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private AlbumStatus status;

    @Column(name = "expected_photo_count")
    private Integer expectedPhotoCount;

    @Column(name = "finalized_at")
    private Instant finalizedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** IDs are assigned in code, so tell Spring Data when to INSERT instead of merge-with-select. */
    @Transient
    private boolean isNew;

    protected Album() {}

    public static Album newDraft(UUID ownerId, String title, Instant now) {
        Album a = new Album();
        a.id = UUID.randomUUID();
        a.ownerId = ownerId;
        a.title = title;
        a.status = AlbumStatus.DRAFT;
        a.createdAt = now;
        a.updatedAt = now;
        a.isNew = true;
        return a;
    }

    /** DRAFT -> FINALIZING, freezing the photo count. Caller must hold the album row lock. */
    public void freeze(int photoCount, Instant now) {
        if (!status.canFinalize()) {
            throw new IllegalStateException("Album " + id + " cannot be finalized from " + status);
        }
        if (photoCount <= 0) {
            throw new IllegalArgumentException("A finalized album needs at least one photo");
        }
        this.status = AlbumStatus.FINALIZING;
        this.expectedPhotoCount = photoCount;
        this.finalizedAt = now;
        this.updatedAt = now;
    }

    /** FINALIZING -> READY. Caller must hold the album row lock and have checked every frozen photo is PROCESSED. */
    public void markReady(Instant now) {
        if (status != AlbumStatus.FINALIZING) {
            throw new IllegalStateException("Album " + id + " cannot become READY from " + status);
        }
        this.status = AlbumStatus.READY;
        this.updatedAt = now;
    }

    public boolean isOwnedBy(UUID userId) {
        return ownerId.equals(userId);
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public String getTitle() {
        return title;
    }

    public AlbumStatus getStatus() {
        return status;
    }

    public Integer getExpectedPhotoCount() {
        return expectedPhotoCount;
    }

    public Instant getFinalizedAt() {
        return finalizedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
