-- Phase 3: FAILED photo state, consumer dedupe markers, transactional outbox.

-- FAILED = image-lambda permanently rejected this upload (photo.rejected). Transient failures never set it.
ALTER TABLE photos DROP CONSTRAINT ck_photos_status;
ALTER TABLE photos ADD CONSTRAINT ck_photos_status
    CHECK (status IN ('PENDING_UPLOAD', 'UPLOADED', 'PROCESSED', 'FAILED'));
ALTER TABLE photos ADD COLUMN failure_reason varchar(64);
ALTER TABLE photos ADD COLUMN failed_at timestamptz;
ALTER TABLE photos ADD CONSTRAINT ck_photos_failed_fields CHECK (
    (status = 'FAILED') = (failure_reason IS NOT NULL AND failed_at IS NOT NULL)
);

-- One row per applied Kafka event. Inserted with ON CONFLICT (event_id) DO NOTHING; 0 rows = duplicate.
CREATE TABLE processed_events (
    event_id    uuid        PRIMARY KEY,
    event_type  varchar(64) NOT NULL,
    album_id    uuid        NOT NULL,
    photo_id    uuid        NOT NULL,
    upload_id   uuid        NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now()
);

-- Transactional outbox. A row is inserted in the same transaction as the state change it announces; a relay
-- publishes it to Kafka afterwards and sets published_at only after the broker acknowledged the send.
CREATE TABLE outbox_events (
    id            uuid        PRIMARY KEY,           -- = the event's stable eventId
    album_id      uuid        NOT NULL REFERENCES albums (id),
    event_type    varchar(64) NOT NULL,
    topic         varchar(128) NOT NULL,
    payload       jsonb       NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    published_at  timestamptz,
    -- Relay lease: a relay instance claims a row until claimed_until, sends it with no DB lock held, then marks it.
    claimed_until timestamptz,
    attempts      integer     NOT NULL DEFAULT 0,
    last_error    varchar(500),
    -- At most one album.ready per album (and per event type in general).
    CONSTRAINT uq_outbox_album_event UNIQUE (album_id, event_type)
);

CREATE INDEX ix_outbox_unpublished ON outbox_events (created_at) WHERE published_at IS NULL;
