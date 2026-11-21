package com.photogallery.gallery.album;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.photogallery.gallery.auth.CurrentUser;
import com.photogallery.gallery.error.ConflictException;
import com.photogallery.gallery.support.IntegrationTestBase;
import com.photogallery.gallery.user.Role;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Proves the album row lock serializes upload creation with finalization.
 * The first two tests hold the lock from a separate JDBC connection so the interleaving is deterministic;
 * the last one is a real race repeated several times and asserts the invariant on every run.
 */
class AlbumLockingIT extends IntegrationTestBase {

    @Autowired
    DataSource dataSource;

    @Autowired
    FinalizeService finalizeService;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    @Test
    void uploadCreationWaitsForAlbumLockThenSeesFinalizedStateAndInsertsNothing() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID albumId = createAlbum(alice, "A");

        Future<MvcResult> upload;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            lockAlbum(holder, albumId);

            upload = pool.submit(() -> requestUploadRaw(alice, albumId, "image/jpeg", 100));
            awaitBlockedOnLock();
            assertThat(upload.isDone()).as("upload must block on the album row lock").isFalse();

            // While holding the lock, the "finalizer" freezes the album.
            try (PreparedStatement ps = holder.prepareStatement(
                    "UPDATE albums SET status = 'FINALIZING', expected_photo_count = 1, finalized_at = now() WHERE id = ?")) {
                ps.setObject(1, albumId);
                ps.executeUpdate();
            }
            holder.commit();
        }

        MvcResult r = upload.get(10, TimeUnit.SECONDS);
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(r).get("code").asText()).isEqualTo("ALBUM_NOT_DRAFT");
        assertThat(photoCount(albumId)).isZero();
    }

    @Test
    void finalizeCommitWaitsForAlbumLockThenDetectsChangedPhotoSet() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID aliceId = jdbc.queryForObject("SELECT id FROM users WHERE username = 'alice'", UUID.class);
        CurrentUser user = new CurrentUser(aliceId, "alice", Role.PHOTOGRAPHER);
        UUID albumId = createAlbum(alice, "A");
        uploadPhoto(alice, albumId, fakeJpeg(100));
        FinalizeService.Snapshot snapshot = finalizeService.preflight(albumId, user);

        Future<Object> commit;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            lockAlbum(holder, albumId);

            commit = pool.submit(() -> {
                try {
                    return finalizeService.commit(albumId, user, snapshot);
                } catch (ConflictException e) {
                    return e;
                }
            });
            awaitBlockedOnLock();
            assertThat(commit.isDone()).as("finalize commit must block on the album row lock").isFalse();

            // While holding the lock, a concurrent upload inserts a photo.
            try (PreparedStatement ps = holder.prepareStatement("""
                    INSERT INTO photos (id, album_id, upload_id, original_key, original_filename,
                                        declared_content_type, declared_size_bytes, status)
                    VALUES (?, ?, ?, ?, 'x.jpg', 'image/jpeg', 10, 'PENDING_UPLOAD')""")) {
                UUID photoId = UUID.randomUUID();
                UUID uploadId = UUID.randomUUID();
                ps.setObject(1, photoId);
                ps.setObject(2, albumId);
                ps.setObject(3, uploadId);
                ps.setString(4, "originals/" + albumId + "/" + photoId + "/" + uploadId + "/source");
                ps.executeUpdate();
            }
            holder.commit();
        }

        Object outcome = commit.get(10, TimeUnit.SECONDS);
        assertThat(outcome).isInstanceOfSatisfying(ConflictException.class,
                e -> assertThat(e.code()).isEqualTo("PHOTO_SET_CHANGED"));
        assertThat(albumStatus(albumId)).isEqualTo("DRAFT");
    }

    @Test
    void racingFinalizeAndUploadsNeverFreezeAnIncompleteOrGrowingSet() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        int iterations = 30;
        int uploaders = 4;
        int finalizedRuns = 0;

        for (int i = 0; i < iterations; i++) {
            UUID albumId = createAlbum(alice, "race-" + i);
            uploadPhoto(alice, albumId, fakeJpeg(64));

            CountDownLatch start = new CountDownLatch(1);
            List<Callable<MvcResult>> tasks = new ArrayList<>();
            tasks.add(() -> {
                start.await();
                return mvc.perform(auth(post("/api/albums/{id}/finalize", albumId), alice)).andReturn();
            });
            for (int u = 0; u < uploaders; u++) {
                tasks.add(() -> {
                    start.await();
                    // Random stagger so finalize sometimes wins; without it uploads always beat the HeadObject preflight.
                    Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextInt(0, 40));
                    return requestUploadRaw(alice, albumId, "image/jpeg", 64);
                });
            }
            List<Future<MvcResult>> futures = tasks.stream().map(pool::submit).toList();
            start.countDown();

            int finalizeStatus = futures.get(0).get(30, TimeUnit.SECONDS).getResponse().getStatus();
            int uploadsCreated = 0;
            for (Future<MvcResult> f : futures.subList(1, futures.size())) {
                int s = f.get(30, TimeUnit.SECONDS).getResponse().getStatus();
                assertThat(s).isIn(201, 409);
                if (s == 201) {
                    uploadsCreated++;
                }
            }

            String albumStatus = albumStatus(albumId);
            long photos = photoCount(albumId);
            if (finalizeStatus == 200) {
                finalizedRuns++;
                Integer expected = jdbc.queryForObject(
                        "SELECT expected_photo_count FROM albums WHERE id = ?", Integer.class, albumId);
                assertThat(albumStatus).isEqualTo("FINALIZING");
                assertThat(uploadsCreated).as("no upload may succeed if finalize won").isZero();
                assertThat(expected).isEqualTo((int) photos).isEqualTo(1);
            } else {
                assertThat(finalizeStatus).isEqualTo(409);
                assertThat(albumStatus).isEqualTo("DRAFT");
                assertThat(photos).isEqualTo(1 + uploadsCreated);
            }
        }
        // Not asserted: which side wins is timing-dependent. Logged for the evidence doc.
        System.out.printf("race: finalize won %d of %d runs%n", finalizedRuns, iterations);
    }

    private static void lockAlbum(Connection c, UUID albumId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM albums WHERE id = ? FOR UPDATE")) {
            ps.setObject(1, albumId);
            ps.executeQuery().close();
        }
    }

    /** Waits until some other session in this database is waiting on a row lock. */
    private void awaitBlockedOnLock() throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            Integer waiting = jdbc.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
                    Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no session became blocked on the album lock within 10s");
    }
}
