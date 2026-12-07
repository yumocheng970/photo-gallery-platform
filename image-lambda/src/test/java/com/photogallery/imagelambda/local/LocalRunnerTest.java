package com.photogallery.imagelambda.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import org.junit.jupiter.api.Test;

class LocalRunnerTest {

    private static final String KEY =
            "originals/11111111-1111-1111-1111-111111111111/22222222-2222-2222-2222-222222222222/"
                    + "33333333-3333-3333-3333-333333333333/source";

    @Test
    void keyModeBuildsOneObjectCreatedRecordFromTheBundledTemplate() throws Exception {
        S3Event event = LocalRunner.eventFromArgs(new String[] {"--key", KEY}, "photo-gallery-local");

        assertThat(event.getRecords()).hasSize(1);
        S3EventNotificationRecord r = event.getRecords().get(0);
        assertThat(r.getEventName()).isEqualTo("ObjectCreated:Put");
        assertThat(r.getS3().getBucket().getName()).isEqualTo("photo-gallery-local");
        assertThat(r.getS3().getObject().getKey()).isEqualTo(KEY);
    }

    @Test
    void explicitBucketOverridesTheDefault() throws Exception {
        S3Event event = LocalRunner.eventFromArgs(new String[] {"--key", KEY, "--bucket", "other"}, "default");

        assertThat(event.getRecords().get(0).getS3().getBucket().getName()).isEqualTo("other");
    }

    @Test
    void rejectsKeysThatWouldNeedUrlEncoding() {
        assertThatThrownBy(() -> LocalRunner.eventFromArgs(new String[] {"--key", "originals/a b"}, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalRunner.eventFromArgs(new String[] {"--key", "x\",\"evil"}, "b"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingBucketKeyAndUnknownFlags() {
        assertThatThrownBy(() -> LocalRunner.eventFromArgs(new String[] {"--key", KEY}, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalRunner.eventFromArgs(new String[] {"--bucket", "b"}, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalRunner.eventFromArgs(new String[] {"--nope", "x"}, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalRunner.eventFromArgs(new String[] {"--key"}, "b"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
