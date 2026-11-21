-- Phase 1 core schema: users, albums, per-album client grants, photos.
-- processed_events / outbox_events arrive in V2 (Phase 3).
-- notification_deliveries lives in the notification-worker's own database (Phase 3), never here.

CREATE TABLE users (
    id            uuid         PRIMARY KEY,
    username      varchar(64)  NOT NULL,
    password_hash varchar(100) NOT NULL,
    role          varchar(16)  NOT NULL,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_users_username UNIQUE (username),
    CONSTRAINT ck_users_role CHECK (role IN ('PHOTOGRAPHER', 'CLIENT'))
);

CREATE TABLE albums (
    id                   uuid         PRIMARY KEY,
    owner_id             uuid         NOT NULL REFERENCES users (id),
    title                varchar(200) NOT NULL,
    status               varchar(16)  NOT NULL,
    -- Frozen photo count, set exactly once by DRAFT -> FINALIZING.
    expected_photo_count integer,
    finalized_at         timestamptz,
    created_at           timestamptz  NOT NULL DEFAULT now(),
    updated_at           timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_albums_status CHECK (status IN ('DRAFT', 'FINALIZING', 'READY')),
    CONSTRAINT ck_albums_frozen CHECK (
        (status = 'DRAFT' AND expected_photo_count IS NULL AND finalized_at IS NULL)
        OR (status <> 'DRAFT' AND expected_photo_count > 0 AND finalized_at IS NOT NULL)
    )
);

CREATE INDEX ix_albums_owner ON albums (owner_id);

-- Revocable grant: a row with revoked_at IS NULL is an active grant.
CREATE TABLE album_access (
    album_id   uuid        NOT NULL REFERENCES albums (id),
    client_id  uuid        NOT NULL REFERENCES users (id),
    granted_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz,
    PRIMARY KEY (album_id, client_id)
);

CREATE INDEX ix_album_access_client ON album_access (client_id);

CREATE TABLE photos (
    id                    uuid         PRIMARY KEY,
    album_id              uuid         NOT NULL REFERENCES albums (id),
    upload_id             uuid         NOT NULL,
    original_key          varchar(512) NOT NULL,
    original_filename     varchar(255) NOT NULL,
    declared_content_type varchar(64)  NOT NULL,
    declared_size_bytes   bigint       NOT NULL,
    status                varchar(16)  NOT NULL,
    preview_key           varchar(512),
    watermarked_key       varchar(512),
    created_at            timestamptz  NOT NULL DEFAULT now(),
    uploaded_at           timestamptz,
    processed_at          timestamptz,
    CONSTRAINT uq_photos_upload_id UNIQUE (upload_id),
    CONSTRAINT uq_photos_original_key UNIQUE (original_key),
    CONSTRAINT uq_photos_preview_key UNIQUE (preview_key),
    CONSTRAINT uq_photos_watermarked_key UNIQUE (watermarked_key),
    CONSTRAINT ck_photos_status CHECK (status IN ('PENDING_UPLOAD', 'UPLOADED', 'PROCESSED')),
    CONSTRAINT ck_photos_size CHECK (declared_size_bytes > 0),
    CONSTRAINT ck_photos_processed_keys CHECK (
        status <> 'PROCESSED' OR (preview_key IS NOT NULL AND watermarked_key IS NOT NULL)
    )
);

-- Stable pagination order within an album.
CREATE INDEX ix_photos_album_created ON photos (album_id, created_at, id);
