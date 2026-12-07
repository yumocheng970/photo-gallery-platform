package com.photogallery.gallery.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.photogallery.gallery.config.AppProperties;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** HeadObject status mapping as real S3 returns it (LocalStack never returns 403, so this is a unit test). */
class S3ObjectStoreHeadTest {

    private static final String KEY = "originals/a/b/c/source";
    private final S3Client s3 = mock(S3Client.class);
    private final S3ObjectStore store = new S3ObjectStore(s3, mock(S3Presigner.class), props());

    @Test
    void existingObjectReturnsSizeAndType() {
        when(s3.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(1234L).contentType("image/jpeg").build());

        assertThat(store.head(KEY)).contains(new StoredObject(1234L, "image/jpeg"));
    }

    @Test
    void bare404MeansMissing() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(status(404));

        assertThat(store.head(KEY)).isEmpty();
    }

    @Test
    void forbiddenIsAConfigurationErrorNotAMissingObject() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(status(403));

        assertThatThrownBy(() -> store.head(KEY))
                .isInstanceOf(ObjectStoreAccessDeniedException.class)
                .hasMessageContaining("s3:ListBucket")
                .hasMessageContaining(KEY);
    }

    @Test
    void otherErrorsPropagate() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(status(503));

        assertThatThrownBy(() -> store.head(KEY)).isInstanceOf(S3Exception.class);
    }

    private static S3Exception status(int code) {
        return (S3Exception) S3Exception.builder().statusCode(code).message("status " + code).build();
    }

    private static AppProperties props() {
        AppProperties p = mock(AppProperties.class);
        AppProperties.S3 s3 = mock(AppProperties.S3.class);
        when(s3.bucket()).thenReturn("photo-gallery-test");
        when(p.s3()).thenReturn(s3);
        return p;
    }
}
