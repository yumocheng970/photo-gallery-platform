package com.photogallery.imagelambda.config;

import com.photogallery.imagelambda.image.ImageLimits;
import java.net.URI;
import java.util.Map;
import java.util.Optional;

/**
 * Settings from environment variables (Lambda configuration, or {@code .env} for the local runner). Names match
 * gallery-service where they mean the same thing. No secrets: on real AWS the function uses its execution role via the
 * default credentials chain; the {@code S3_EMULATOR_*} keys exist only for LocalStack's dummy credentials.
 *
 * @param endpoint empty = real AWS S3; set to e.g. http://localhost:4566 for LocalStack
 */
public record LambdaConfig(String bucket, String region, Optional<URI> endpoint, boolean pathStyle,
                           Optional<String> emulatorAccessKey, Optional<String> emulatorSecretKey, ImageLimits limits) {

    public static LambdaConfig fromEnv(Map<String, String> env) {
        String bucket = required(env, "S3_BUCKET");
        String region = env.getOrDefault("AWS_REGION", "us-east-1"); // the Lambda runtime always sets AWS_REGION
        ImageLimits d = ImageLimits.DEFAULTS;
        ImageLimits limits = new ImageLimits(
                longOr(env, "IMAGE_MAX_OBJECT_BYTES", d.maxObjectBytes()),
                (int) longOr(env, "IMAGE_MAX_WIDTH", d.maxWidth()),
                (int) longOr(env, "IMAGE_MAX_HEIGHT", d.maxHeight()),
                longOr(env, "IMAGE_MAX_PIXELS", d.maxPixels()));
        return new LambdaConfig(bucket, region,
                optional(env, "S3_ENDPOINT").map(URI::create),
                Boolean.parseBoolean(env.getOrDefault("S3_PATH_STYLE", "false")),
                optional(env, "S3_EMULATOR_ACCESS_KEY"),
                optional(env, "S3_EMULATOR_SECRET_KEY"),
                limits);
    }

    private static String required(Map<String, String> env, String name) {
        return optional(env, name).orElseThrow(() -> new IllegalStateException("Missing required env var " + name));
    }

    private static Optional<String> optional(Map<String, String> env, String name) {
        return Optional.ofNullable(env.get(name)).map(String::strip).filter(s -> !s.isEmpty());
    }

    private static long longOr(Map<String, String> env, String name, long fallback) {
        return optional(env, name).map(Long::parseLong).orElse(fallback);
    }
}
