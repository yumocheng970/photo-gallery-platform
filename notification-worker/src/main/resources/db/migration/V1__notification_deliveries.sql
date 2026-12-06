-- notification-worker's OWN database: it never reads or writes the gallery database.
-- One row per (album, notification type): the dedupe key that keeps a redelivered album.ready from producing a
-- second visible notification.
CREATE TABLE notification_deliveries (
    album_id          uuid        NOT NULL,
    notification_type varchar(64) NOT NULL,
    event_id          uuid        NOT NULL,
    owner_id          uuid        NOT NULL,
    photo_count       integer     NOT NULL,
    delivered_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (album_id, notification_type)
);
