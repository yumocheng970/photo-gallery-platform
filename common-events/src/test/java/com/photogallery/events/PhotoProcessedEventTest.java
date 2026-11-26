package com.photogallery.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PhotoProcessedEventTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final UUID album = UUID.randomUUID();
    private final UUID photo = UUID.randomUUID();
    private final UUID upload = UUID.randomUUID();

    private PhotoProcessedEvent event(Instant at) {
        String base = album + "/" + photo + "/" + upload;
        return PhotoProcessedEvent.of(album, photo, upload, "originals/" + base + "/source",
                "processed/" + base + "/preview.jpg", "processed/" + base + "/watermarked.jpg", at);
    }

    @Test
    void factoryFillsTypeVersionAndStableId() {
        PhotoProcessedEvent e = event(Instant.parse("2026-11-25T10:00:00Z"));
        assertThat(e.eventType()).isEqualTo("photo.processed").isEqualTo(Topics.PHOTO_PROCESSED);
        assertThat(e.schemaVersion()).isEqualTo(1);
        assertThat(e.eventId()).isEqualTo(EventIds.stable(photo, upload, "photo.processed"));
    }

    @Test
    void retryAtALaterTimeKeepsTheSameEventId() {
        assertThat(event(Instant.parse("2026-11-25T10:00:00Z")).eventId())
                .isEqualTo(event(Instant.parse("2026-11-25T10:05:00Z")).eventId());
    }

    @Test
    void jsonHasEveryContractFieldAndRoundTrips() throws Exception {
        PhotoProcessedEvent e = event(Instant.parse("2026-11-25T10:00:00Z"));
        String json = JSON.writeValueAsString(e);

        JsonNode tree = JSON.readTree(json);
        assertThat(tree.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "eventId", "eventType", "schemaVersion", "occurredAt", "albumId", "photoId", "uploadId",
                "originalKey", "previewKey", "watermarkedKey");
        assertThat(tree.get("occurredAt").asText()).isEqualTo("2026-11-25T10:00:00Z");

        assertThat(JSON.readValue(json, PhotoProcessedEvent.class)).isEqualTo(e);
    }
}
