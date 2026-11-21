package com.photogallery.gallery.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** All application-specific settings, validated at startup so misconfiguration fails fast. */
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(@Valid @NotNull Jwt jwt, @Valid @NotNull S3 s3, @Valid @NotNull Upload upload) {

    /**
     * @param secret base64-encoded HMAC key (at least 32 bytes decoded). Supplied via env, never committed.
     */
    public record Jwt(@NotBlank String secret, @NotBlank String issuer, @NotNull Duration ttl) {}

    /**
     * @param endpoint        optional endpoint override (LocalStack); empty means real AWS
     * @param presignEndpoint optional host used inside presigned URLs, for when the client reaches S3 via a
     *                        different address than the service does (containers vs host); defaults to endpoint
     * @param accessKey       optional static credentials, intended ONLY for a local emulator; empty means the
     *                        default AWS credentials chain (env, profile, workload identity)
     */
    public record S3(
            @NotBlank String bucket,
            @NotBlank String region,
            URI endpoint,
            URI presignEndpoint,
            boolean pathStyle,
            String accessKey,
            String secretKey,
            @NotNull Duration presignPutTtl,
            @NotNull Duration presignGetTtl) {

        public URI effectivePresignEndpoint() {
            return presignEndpoint != null ? presignEndpoint : endpoint;
        }

        public boolean hasStaticCredentials() {
            return accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank();
        }
    }

    public record Upload(@Min(1) long maxSizeBytes, @NotEmpty Set<String> allowedContentTypes) {}
}
