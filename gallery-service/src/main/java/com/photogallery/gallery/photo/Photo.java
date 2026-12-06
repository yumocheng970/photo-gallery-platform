package com.photogallery.gallery.photo;

import com.photogallery.gallery.storage.S3KeyFactory;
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
@Table(name = "photos")
public class Photo implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "album_id", nullable = false)
    private UUID albumId;

    @Column(name = "upload_id", nullable = false, unique = true)
    private UUID uploadId;

    @Column(name = "original_key", nullable = false, unique = true, length = 512)
    private String originalKey;

    @Column(name = "original_filename", nullable = false, length = 255)
    private String originalFilename;

    @Column(name = "declared_content_type", nullable = false, length = 64)
    private String declaredContentType;

    @Column(name = "declared_size_bytes", nullable = false)
    private long declaredSizeBytes;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PhotoStatus status;

    @Column(name = "preview_key", length = 512)
    private String previewKey;

    @Column(name = "watermarked_key", length = 512)
    private String watermarkedKey;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "uploaded_at")
    private Instant uploadedAt;

    @Column(name = "processed_at")
    private Instant processedAt;

    @Column(name = "failure_reason", length = 64)
    private String failureReason;

    @Column(name = "failed_at")
    private Instant failedAt;

    @Transient
    private boolean isNew;

    protected Photo() {}

    /** New upload attempt: fresh photoId + uploadId, so the original key is never reused. */
    public static Photo newPending(UUID albumId, String filename, String contentType, long sizeBytes, Instant now) {
        Photo p = new Photo();
        p.id = UUID.randomUUID();
        p.albumId = albumId;
        p.uploadId = UUID.randomUUID();
        p.originalKey = S3KeyFactory.originalKey(albumId, p.id, p.uploadId);
        p.originalFilename = filename;
        p.declaredContentType = contentType;
        p.declaredSizeBytes = sizeBytes;
        p.status = PhotoStatus.PENDING_UPLOAD;
        p.createdAt = now;
        p.isNew = true;
        return p;
    }

    /**
     * Conditional PENDING_UPLOAD -> UPLOADED. Returns false (no-op) if the photo is already UPLOADED, PROCESSED or
     * FAILED. Caller must hold the album row lock and have verified the object with HeadObject.
     */
    public boolean markUploaded(Instant now) {
        if (!status.canAdvanceTo(PhotoStatus.UPLOADED)) {
            return false;
        }
        this.status = PhotoStatus.UPLOADED;
        this.uploadedAt = now;
        return true;
    }

    /**
     * -> PROCESSED with the processed keys from a validated photo.processed event. Returns false (no-op) if the
     * transition is not allowed (already PROCESSED or FAILED). Caller must hold the album row lock.
     */
    public boolean markProcessed(String previewKey, String watermarkedKey, Instant now) {
        if (!status.canAdvanceTo(PhotoStatus.PROCESSED)) {
            return false;
        }
        this.status = PhotoStatus.PROCESSED;
        this.previewKey = previewKey;
        this.watermarkedKey = watermarkedKey;
        this.processedAt = now;
        return true;
    }

    /**
     * -> FAILED from a validated photo.rejected event (permanent rejection only). Returns false (no-op) if the
     * transition is not allowed (already PROCESSED or FAILED). Caller must hold the album row lock.
     */
    public boolean markFailed(String reason, Instant now) {
        if (!status.canAdvanceTo(PhotoStatus.FAILED)) {
            return false;
        }
        this.status = PhotoStatus.FAILED;
        this.failureReason = reason;
        this.failedAt = now;
        return true;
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

    public UUID getAlbumId() {
        return albumId;
    }

    public UUID getUploadId() {
        return uploadId;
    }

    public String getOriginalKey() {
        return originalKey;
    }

    public String getOriginalFilename() {
        return originalFilename;
    }

    public String getDeclaredContentType() {
        return declaredContentType;
    }

    public long getDeclaredSizeBytes() {
        return declaredSizeBytes;
    }

    public PhotoStatus getStatus() {
        return status;
    }

    public String getPreviewKey() {
        return previewKey;
    }

    public String getWatermarkedKey() {
        return watermarkedKey;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUploadedAt() {
        return uploadedAt;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getFailedAt() {
        return failedAt;
    }
}
