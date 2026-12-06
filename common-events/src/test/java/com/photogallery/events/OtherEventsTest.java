package com.photogallery.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OtherEventsTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final UUID album = UUID.randomUUID();
    private final UUID photo = UUID.randomUUID();
    private final UUID upload = UUID.randomUUID();

    @Test
    void rejectedEventHasStableIdDistinctFromProcessed() throws Exception {
        PhotoRejectedEvent a = PhotoRejectedEvent.of(album, photo, upload, "originals/k", "UNSUPPORTED_FORMAT",
                "not an image", Instant.parse("2026-12-06T10:00:00Z"));
        PhotoRejectedEvent b = PhotoRejectedEvent.of(album, photo, upload, "originals/k", "UNSUPPORTED_FORMAT",
                "not an image", Instant.parse("2026-12-06T10:05:00Z"));
        assertThat(a.eventId()).isEqualTo(b.eventId())
                .isNotEqualTo(EventIds.stable(photo, upload, PhotoProcessedEvent.EVENT_TYPE));
        assertThat(a.eventType()).isEqualTo(Topics.PHOTO_REJECTED);

        String json = JSON.writeValueAsString(a);
        JsonNode tree = JSON.readTree(json);
        assertThat(tree.fieldNames()).toIterable().containsExactlyInAnyOrder("eventId", "eventType", "schemaVersion",
                "occurredAt", "albumId", "photoId", "uploadId", "originalKey", "reason", "detail");
        assertThat(JSON.readValue(json, PhotoRejectedEvent.class)).isEqualTo(a);
    }

    @Test
    void albumReadyIdIsStablePerAlbum() throws Exception {
        UUID owner = UUID.randomUUID();
        AlbumReadyEvent a = AlbumReadyEvent.of(album, owner, 3, Instant.parse("2026-12-06T10:00:00Z"));
        assertThat(a.eventId()).isEqualTo(EventIds.forAlbum(album, "album.ready"))
                .isNotEqualTo(EventIds.forAlbum(UUID.randomUUID(), "album.ready"));
        assertThat(a.eventType()).isEqualTo(Topics.ALBUM_READY);
        assertThat(JSON.readValue(JSON.writeValueAsString(a), AlbumReadyEvent.class)).isEqualTo(a);
    }

    @Test
    void missingRequiredFieldFailsConstruction() {
        assertThatThrownBy(() -> new PhotoRejectedEvent(UUID.randomUUID(), "photo.rejected", 1, Instant.now(), album,
                photo, upload, "k", null, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void dltNaming() {
        assertThat(Topics.dlt(Topics.PHOTO_PROCESSED)).isEqualTo("photo.processed.DLT");
    }
}
