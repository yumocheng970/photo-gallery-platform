package com.photogallery.imagelambda.key;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class KeysTest {

    private static final UUID A = UUID.fromString("0f0e0d0c-0b0a-4909-8807-060504030201");
    private static final UUID P = UUID.fromString("1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293");
    private static final UUID U = UUID.fromString("2b2c2d2e-2f30-4132-9334-353637383940");
    private static final String VALID = "originals/" + A + "/" + P + "/" + U + "/source";

    @Test
    void parsesTheExactOriginalsLayout() {
        assertThat(OriginalKey.parse(VALID)).contains(new OriginalKey(A, P, U));
        assertThat(new OriginalKey(A, P, U).key()).isEqualTo(VALID);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "",
            "processed/0f0e0d0c-0b0a-4909-8807-060504030201/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/preview.jpg",
            "originals/0f0e0d0c-0b0a-4909-8807-060504030201/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/other",
            "originals/0f0e0d0c-0b0a-4909-8807-060504030201/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/source/x",
            "originals/0f0e0d0c-0b0a-4909-8807-060504030201/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/source",
            "originals/not-a-uuid/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/source",
            // upper-case is a valid UUID but not the canonical spelling gallery-service writes
            "originals/0F0E0D0C-0B0A-4909-8807-060504030201/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/source",
            "/originals/0f0e0d0c-0b0a-4909-8807-060504030201/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/source",
            "originals/../processed/1a1b1c1d-1e1f-4a2b-8c3d-4e5f60718293/2b2c2d2e-2f30-4132-9334-353637383940/source"
    })
    void rejectsAnythingElse(String key) {
        assertThat(OriginalKey.parse(key)).isEmpty();
    }

    @Test
    void processedKeysAreDeterministicAndUnderProcessed() {
        ProcessedKeys k = ProcessedKeys.of(new OriginalKey(A, P, U));
        assertThat(k.previewKey()).isEqualTo("processed/" + A + "/" + P + "/" + U + "/preview.jpg");
        assertThat(k.watermarkedKey()).isEqualTo("processed/" + A + "/" + P + "/" + U + "/watermarked.jpg");
        assertThat(ProcessedKeys.of(new OriginalKey(A, P, U))).isEqualTo(k);
    }

    @Test
    void aNewUploadIdGetsNewOutputKeys() {
        UUID otherUpload = UUID.randomUUID();
        assertThat(ProcessedKeys.of(new OriginalKey(A, P, otherUpload)).previewKey())
                .isNotEqualTo(ProcessedKeys.of(new OriginalKey(A, P, U)).previewKey());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"originals/x/source", "processed/../originals/x", "x/processed/a.jpg", ""})
    void writeGuardRefusesAnythingOutsideProcessed(String key) {
        assertThatIllegalArgumentException().isThrownBy(() -> ProcessedKeys.requireProcessedPrefix(key));
    }
}
