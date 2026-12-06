package com.photogallery.gallery.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.gallery.album.AlbumResponse;
import com.photogallery.gallery.album.AlbumStatus;
import com.photogallery.gallery.album.FinalizeService;
import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.support.IntegrationTestBase;
import com.photogallery.gallery.user.Role;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The consumer's DB logic, called directly (no Kafka) so every ordering can be forced deterministically.
 * Kafka delivery, retries and DLT are covered by {@link KafkaPipelineIT} and {@link DeadLetterFailureIT}.
 */
class PhotoEventServiceIT extends IntegrationTestBase {

    @Autowired
    PhotoEventService service;

    @Autowired
    FinalizeService finalizeService;

    private String alice;
    private UUID aliceId;

    private void setUpAlice() throws Exception {
        alice = userToken("alice", "PHOTOGRAPHER");
        aliceId = jdbc.queryForObject("SELECT id FROM users WHERE username = 'alice'", UUID.class);
    }

    /** Upload + /complete, so the photo is UPLOADED and finalize needs no S3 preflight for it. */
    private UUID uploadedPhoto(UUID albumId) throws Exception {
        UUID photoId = uploadPhoto(alice, albumId, fakeJpeg(100));
        mvc.perform(auth(post("/api/photos/{id}/complete", photoId), alice)).andExpect(status().isOk());
        return photoId;
    }

    private EventOutcome processed(UUID photoId) {
        return service.applyProcessed(processedEventFor(photoId), RecordRef.NONE);
    }

    @Test
    void processedEventAdvancesPhotoAndStoresKeys() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);

        assertThat(processed(photo)).isEqualTo(EventOutcome.APPLIED);

        Map<String, Object> row = jdbc.queryForMap("SELECT status, preview_key, watermarked_key FROM photos WHERE id = ?", photo);
        assertThat(row.get("status")).isEqualTo("PROCESSED");
        assertThat((String) row.get("preview_key")).startsWith("processed/").endsWith("/preview.jpg");
        assertThat((String) row.get("watermarked_key")).endsWith("/watermarked.jpg");
        assertThat(albumStatus(album)).isEqualTo("DRAFT"); // not finalized yet: never READY
        assertThat(outboxRows(album)).isZero();
    }

    @Test
    void duplicateEventIsANoOp() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        PhotoProcessedEvent e = processedEventFor(photo);

        assertThat(service.applyProcessed(e, RecordRef.NONE)).isEqualTo(EventOutcome.APPLIED);
        assertThat(service.applyProcessed(e, RecordRef.NONE)).isEqualTo(EventOutcome.DUPLICATE);
        assertThat(service.applyProcessed(e, RecordRef.NONE)).isEqualTo(EventOutcome.DUPLICATE);
        assertThat(processedEventRows()).isEqualTo(1);
    }

    @Test
    void processingBeforeFinalize_finalizeDecidesReady() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID p1 = uploadedPhoto(album);
        UUID p2 = uploadedPhoto(album);
        processed(p1);
        processed(p2);

        mvc.perform(auth(post("/api/albums/{id}/finalize", album), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));
        assertThat(outboxRows(album)).isEqualTo(1);
    }

    @Test
    void finalizeBeforeProcessing_lastEventDecidesReady() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID p1 = uploadedPhoto(album);
        UUID p2 = uploadedPhoto(album);
        mvc.perform(auth(post("/api/albums/{id}/finalize", album), alice))
                .andExpect(jsonPath("$.status").value("FINALIZING"));

        processed(p1);
        assertThat(albumStatus(album)).isEqualTo("FINALIZING");
        assertThat(outboxRows(album)).isZero();
        processed(p2);
        assertThat(albumStatus(album)).isEqualTo("READY");
        assertThat(outboxRows(album)).isEqualTo(1);

        String payload = jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE album_id = ?", String.class, album);
        assertThat(json.readTree(payload).get("photoCount").asInt()).isEqualTo(2);
        assertThat(json.readTree(payload).get("eventType").asText()).isEqualTo("album.ready");
    }

    @Test
    void rejectedInDraft_blocksFinalize_untilDeleted() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID good = uploadedPhoto(album);
        UUID bad = uploadedPhoto(album);
        processed(good);

        assertThat(service.applyRejected(rejectedEventFor(bad, "UNSUPPORTED_FORMAT"), RecordRef.NONE))
                .isEqualTo(EventOutcome.APPLIED);
        assertThat(photoStatus(bad)).isEqualTo("FAILED");

        mvc.perform(auth(get("/api/photos/{id}/status", bad), alice))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("UNSUPPORTED_FORMAT"));
        mvc.perform(auth(post("/api/albums/{id}/finalize", album), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PHOTOS_FAILED"));

        mvc.perform(auth(delete("/api/photos/{id}", bad), alice)).andExpect(status().isNoContent());
        mvc.perform(auth(post("/api/albums/{id}/finalize", album), alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));
    }

    @Test
    void rejectedAfterFinalize_albumStaysFinalizing_withVisibleCounts() throws Exception {
        setUpAlice();
        String carol = userToken("carol", "CLIENT");
        UUID album = createAlbum(alice, "A");
        UUID good = uploadedPhoto(album);
        UUID bad = uploadedPhoto(album);
        mvc.perform(auth(jsonBody(post("/api/albums/{id}/access", album), Map.of("clientUsername", "carol")), alice));
        mvc.perform(auth(post("/api/albums/{id}/finalize", album), alice)).andExpect(status().isOk());

        service.applyRejected(rejectedEventFor(bad, "DECODE_FAILED"), RecordRef.NONE);
        processed(good);

        assertThat(albumStatus(album)).isEqualTo("FINALIZING");
        assertThat(outboxRows(album)).isZero();
        mvc.perform(auth(get("/api/albums/{id}", album), alice))
                .andExpect(jsonPath("$.processedPhotoCount").value(1))
                .andExpect(jsonPath("$.failedPhotoCount").value(1));
        // Clients get neither the counts nor any photo of a non-READY album.
        mvc.perform(auth(get("/api/albums/{id}", album), carol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.failedPhotoCount").doesNotExist())
                .andExpect(jsonPath("$.processedPhotoCount").doesNotExist());
        mvc.perform(auth(get("/api/photos/{id}/status", bad), carol)).andExpect(status().isNotFound());
        // Owner cannot delete from a FINALIZING album (documented limitation: no recovery path yet).
        mvc.perform(auth(delete("/api/photos/{id}", bad), alice))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALBUM_NOT_DRAFT"));
    }

    @Test
    void processedAndRejected_firstCommittedWins_inBothOrders() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID a = uploadedPhoto(album);
        UUID b = uploadedPhoto(album);

        service.applyRejected(rejectedEventFor(a, "DECODE_FAILED"), RecordRef.NONE);
        assertThat(processed(a)).isEqualTo(EventOutcome.CONFLICT);
        assertThat(photoStatus(a)).isEqualTo("FAILED");

        processed(b);
        assertThat(service.applyRejected(rejectedEventFor(b, "DECODE_FAILED"), RecordRef.NONE))
                .isEqualTo(EventOutcome.CONFLICT);
        assertThat(photoStatus(b)).isEqualTo("PROCESSED");
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM photos WHERE id = ?", String.class, b)).isNull();
    }

    @Test
    void lateCompleteNeverRegressesTerminalStates() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadPhoto(alice, album, fakeJpeg(100)); // PENDING_UPLOAD: /complete skipped
        processed(photo);
        mvc.perform(auth(post("/api/photos/{id}/complete", photo), alice))
                .andExpect(jsonPath("$.status").value("PROCESSED"));
        assertThat(photoStatus(photo)).isEqualTo("PROCESSED");
    }

    @Test
    void unknownDeletedOrStaleUploadEventsAreDiscarded() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        PhotoProcessedEvent real = processedEventFor(photo);

        // Older upload attempt of the same photo id: different uploadId.
        UUID staleUpload = UUID.randomUUID();
        PhotoProcessedEvent stale = PhotoProcessedEvent.of(album, photo, staleUpload,
                "originals/" + album + "/" + photo + "/" + staleUpload + "/source",
                "processed/" + album + "/" + photo + "/" + staleUpload + "/preview.jpg",
                "processed/" + album + "/" + photo + "/" + staleUpload + "/watermarked.jpg", real.occurredAt());
        assertThat(service.applyProcessed(stale, RecordRef.NONE)).isEqualTo(EventOutcome.DISCARDED);

        // Unknown album.
        UUID otherAlbum = UUID.randomUUID();
        PhotoProcessedEvent unknown = PhotoProcessedEvent.of(otherAlbum, photo, real.uploadId(), real.originalKey(),
                real.previewKey(), real.watermarkedKey(), real.occurredAt());
        assertThat(service.applyProcessed(unknown, RecordRef.NONE)).isEqualTo(EventOutcome.DISCARDED);

        // Deleted pending photo whose presigned URL was still used.
        UUID pending = UUID.fromString(requestUpload(alice, album, fakeJpeg(100)).get("photoId").asText());
        PhotoProcessedEvent forDeleted = processedEventFor(pending);
        mvc.perform(auth(delete("/api/photos/{id}", pending), alice)).andExpect(status().isNoContent());
        assertThat(service.applyProcessed(forDeleted, RecordRef.NONE)).isEqualTo(EventOutcome.DISCARDED);

        assertThat(processedEventRows()).isZero();
        assertThat(photoStatus(photo)).isEqualTo("UPLOADED");
    }

    @Test
    void contradictingKeysAreInvalidNotApplied() throws Exception {
        setUpAlice();
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadedPhoto(album);
        PhotoProcessedEvent e = processedEventFor(photo);
        PhotoProcessedEvent wrong = new PhotoProcessedEvent(e.eventId(), e.eventType(), e.schemaVersion(), e.occurredAt(),
                e.albumId(), e.photoId(), e.uploadId(), e.originalKey(), "processed/elsewhere/preview.jpg",
                e.watermarkedKey());

        assertThatThrownBy(() -> service.applyProcessed(wrong, RecordRef.NONE)).isInstanceOf(InvalidEventException.class);
        assertThat(photoStatus(photo)).isEqualTo("UPLOADED");
        assertThat(processedEventRows()).isZero(); // rolled back with the transaction
    }

    /**
     * finalize vs the last photo.processed event, truly concurrent. Both take the album row lock first and both run
     * the same READY check, so whichever commits second sees the other's change. Invariant every iteration: READY
     * exactly once and exactly one outbox row (no missed READY, no duplicate album.ready).
     */
    @Test
    void finalizeRacingLastProcessedEvent_readyAndOutboxExactlyOnce() throws Exception {
        setUpAlice();
        CurrentUser owner = new CurrentUser(aliceId, "alice", Role.PHOTOGRAPHER);
        int finalizeDecided = 0;
        int iterations = 20;
        for (int i = 0; i < iterations; i++) {
            UUID album = createAlbum(alice, "race-" + i);
            UUID p1 = uploadedPhoto(album);
            UUID p2 = uploadedPhoto(album);
            processed(p1);
            PhotoProcessedEvent last = processedEventFor(p2);

            int stagger = ThreadLocalRandom.current().nextInt(0, 20);
            CompletableFuture<AlbumResponse> fin = CompletableFuture.supplyAsync(() -> finalizeService.finalizeAlbum(album, owner));
            CompletableFuture<EventOutcome> evt = CompletableFuture.supplyAsync(() -> {
                sleep(stagger);
                return service.applyProcessed(last, RecordRef.NONE);
            });
            AlbumResponse finalized = fin.join();
            assertThat(evt.join()).isEqualTo(EventOutcome.APPLIED);

            assertThat(albumStatus(album)).as("iteration %d", i).isEqualTo("READY");
            assertThat(outboxRows(album)).as("iteration %d", i).isEqualTo(1);
            if (finalized.status() == AlbumStatus.READY) {
                finalizeDecided++; // the event committed first; finalize found every photo PROCESSED
            }
        }
        // Not asserted (timing-dependent); printed so the evidence shows both branches were exercised.
        System.out.printf("race: finalize decided READY in %d/%d iterations, the event in the rest%n", finalizeDecided, iterations);
    }

    private static void sleep(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
