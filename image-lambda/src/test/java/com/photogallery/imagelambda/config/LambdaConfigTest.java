package com.photogallery.imagelambda.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.photogallery.imagelambda.image.ImageLimits;
import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LambdaConfigTest {

    @Test
    void realAwsDefaults() {
        LambdaConfig c = LambdaConfig.fromEnv(Map.of("S3_BUCKET", "b", "AWS_REGION", "eu-west-1"));
        assertThat(c.bucket()).isEqualTo("b");
        assertThat(c.region()).isEqualTo("eu-west-1");
        assertThat(c.endpoint()).isEmpty();          // real S3
        assertThat(c.emulatorAccessKey()).isEmpty(); // execution role via the default chain
        assertThat(c.pathStyle()).isFalse();
        assertThat(c.limits()).isEqualTo(ImageLimits.DEFAULTS);
    }

    @Test
    void localStackAndCustomLimits() {
        LambdaConfig c = LambdaConfig.fromEnv(Map.of(
                "S3_BUCKET", "b", "S3_ENDPOINT", "http://localhost:4566", "S3_PATH_STYLE", "true",
                "S3_EMULATOR_ACCESS_KEY", "test", "S3_EMULATOR_SECRET_KEY", "test",
                "IMAGE_MAX_PIXELS", "1000", "IMAGE_MAX_OBJECT_BYTES", "2048"));
        assertThat(c.endpoint()).contains(URI.create("http://localhost:4566"));
        assertThat(c.pathStyle()).isTrue();
        assertThat(c.limits().maxPixels()).isEqualTo(1000);
        assertThat(c.limits().maxObjectBytes()).isEqualTo(2048);
    }

    @Test
    void bucketIsRequiredAndBlankCountsAsMissing() {
        assertThatIllegalStateException().isThrownBy(() -> LambdaConfig.fromEnv(Map.of()));
        assertThatIllegalStateException().isThrownBy(() -> LambdaConfig.fromEnv(Map.of("S3_BUCKET", "  ")));
    }
}
