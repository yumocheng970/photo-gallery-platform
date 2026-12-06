package com.photogallery.gallery.photo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.photogallery.gallery.config.AppProperties;
import com.photogallery.gallery.error.BadRequestException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

class UploadPolicyTest {

    private static final long MAX = 1000;

    private final UploadPolicy policy = new UploadPolicy(new AppProperties(
            new AppProperties.Jwt("x", "x", Duration.ofMinutes(1)),
            new AppProperties.S3("b", "us-east-1", null, null, false, null, null, Duration.ofMinutes(1), Duration.ofMinutes(1)),
            new AppProperties.Upload(MAX, Set.of("image/jpeg", "image/png")),
            new AppProperties.Kafka("g", new AppProperties.Kafka.Retry(0, Duration.ofMillis(1), 1.0, Duration.ofMillis(1), Duration.ofSeconds(1))),
            new AppProperties.Outbox(Duration.ofSeconds(1), Duration.ofSeconds(1), 1, Duration.ofSeconds(1))));

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void acceptsJpegAndPngAndNormalizesCase() {
        assertThat(policy.validate(new UploadRequest("a.jpg", "IMAGE/JPEG", 10))).isEqualTo("image/jpeg");
        assertThat(policy.validate(new UploadRequest("a.png", "image/png", MAX))).isEqualTo("image/png");
    }

    @Test
    void rejectsOtherContentTypes() {
        for (String type : new String[] {"image/gif", "image/svg+xml", "text/html", "application/octet-stream"}) {
            assertThatThrownBy(() -> policy.validate(new UploadRequest("a", type, 10)))
                    .isInstanceOf(BadRequestException.class)
                    .extracting(e -> ((BadRequestException) e).code())
                    .isEqualTo("UNSUPPORTED_CONTENT_TYPE");
        }
    }

    @Test
    void rejectsOversizedDeclaredSize() {
        assertThatThrownBy(() -> policy.validate(new UploadRequest("a.jpg", "image/jpeg", MAX + 1)))
                .isInstanceOf(BadRequestException.class)
                .extracting(e -> ((BadRequestException) e).code())
                .isEqualTo("FILE_TOO_LARGE");
    }

    @Test
    void beanValidationRejectsPathSeparatorsControlCharsAndNonPositiveSize() {
        assertThat(validator.validate(new UploadRequest("../x.jpg", "image/jpeg", 10))).isNotEmpty();
        assertThat(validator.validate(new UploadRequest("a\\b.jpg", "image/jpeg", 10))).isNotEmpty();
        assertThat(validator.validate(new UploadRequest("a\nb.jpg", "image/jpeg", 10))).isNotEmpty();
        assertThat(validator.validate(new UploadRequest("ok.jpg", "image/jpeg", 0))).isNotEmpty();
        assertThat(validator.validate(new UploadRequest("My Photo (1).jpg", "image/jpeg", 10))).isEmpty();
    }
}
