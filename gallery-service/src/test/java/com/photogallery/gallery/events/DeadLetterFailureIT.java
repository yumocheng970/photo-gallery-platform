package com.photogallery.gallery.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.photogallery.events.Topics;
import com.photogallery.gallery.support.IntegrationTestBase;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * If the dead-letter publish itself fails, the original record must NOT be acknowledged: it stays uncommitted and is
 * retried, and records behind it on the same partition wait (nothing is skipped). The failure is real: the DLT topic
 * is deleted and broker auto-creation is off, so the send times out.
 */
class DeadLetterFailureIT extends IntegrationTestBase {

    private static final String DLT = Topics.dlt(Topics.PHOTO_PROCESSED);

    @AfterEach
    void restoreDlt() throws Exception {
        ensureDltExists();
    }

    @Test
    void failedDltPublishKeepsTheRecordForRetry_thenDeliversOnceTheDltIsBack() throws Exception {
        String alice = userToken("alice", "PHOTOGRAPHER");
        UUID album = createAlbum(alice, "A");
        UUID photo = uploadPhoto(alice, album, fakeJpeg(100));
        mvc.perform(auth(post("/api/photos/{id}/complete", photo), alice)).andExpect(status().isOk());

        deleteDlt();
        String marker = "poison-" + UUID.randomUUID();
        RecordMetadata poison = send(Topics.PHOTO_PROCESSED, album.toString(), marker);
        RecordMetadata behind = sendEvent(Topics.PHOTO_PROCESSED, album, processedEventFor(photo));
        assertThat(behind.partition()).isEqualTo(poison.partition());

        // Several DLT attempts fail (max.block.ms = 2s each in tests). The offset must not move past the poison
        // record, and the valid record behind it must not be processed or skipped.
        Thread.sleep(8_000);
        assertThat(committedOffset(Topics.PHOTO_PROCESSED, poison.partition())).isLessThanOrEqualTo(poison.offset());
        assertThat(photoStatus(photo)).isEqualTo("UPLOADED");

        ensureDltExists();

        await().atMost(Duration.ofSeconds(60)).until(() -> readTopic(DLT, Duration.ofSeconds(2),
                rs -> rs.stream().anyMatch(r -> marker.equals(r.value()))).stream().anyMatch(r -> marker.equals(r.value())));
        await().atMost(Duration.ofSeconds(30)).until(() -> "PROCESSED".equals(photoStatus(photo)));
        await().atMost(Duration.ofSeconds(30))
                .until(() -> committedOffset(Topics.PHOTO_PROCESSED, poison.partition()) > behind.offset());
        // Delivered to the DLT exactly once, even though the send was attempted several times.
        long copies = readTopic(DLT, Duration.ofSeconds(3), rs -> false).stream().filter(r -> marker.equals(r.value())).count();
        assertThat(copies).isEqualTo(1);
    }

    private static void deleteDlt() throws Exception {
        try (Admin admin = admin()) {
            admin.deleteTopics(List.of(DLT)).all().get(30, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(30)).until(() -> !admin.listTopics().names().get().contains(DLT));
        }
    }

    private static void ensureDltExists() throws Exception {
        try (Admin admin = admin()) {
            await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(() -> {
                Set<String> names = admin.listTopics().names().get();
                if (!names.contains(DLT)) {
                    admin.createTopics(List.of(new NewTopic(DLT, 3, (short) 1))).all().get();
                }
                return admin.listTopics().names().get().contains(DLT);
            });
        }
    }
}
