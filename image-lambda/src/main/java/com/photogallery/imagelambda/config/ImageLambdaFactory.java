package com.photogallery.imagelambda.config;

import com.photogallery.imagelambda.image.ImageDecoder;
import com.photogallery.imagelambda.image.ImageRenderer;
import com.photogallery.imagelambda.image.Watermark;
import com.photogallery.imagelambda.log.StructuredLog;
import com.photogallery.imagelambda.pipeline.BatchProcessor;
import com.photogallery.imagelambda.pipeline.PhotoProcessor;
import com.photogallery.imagelambda.publish.KafkaProcessedEventPublisher;
import com.photogallery.imagelambda.publish.KafkaSecurity;
import java.time.Duration;
import com.photogallery.imagelambda.publish.ProcessedEventPublisher;
import com.photogallery.imagelambda.storage.ObjectStorage;
import com.photogallery.imagelambda.storage.S3ObjectStorage;
import java.time.Clock;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

/** Hand-wired object graph (no DI container): built once per Lambda execution environment, reused across invocations. */
public final class ImageLambdaFactory {

    private ImageLambdaFactory() {
    }

    public static BatchProcessor fromEnvironment() {
        LambdaConfig config = LambdaConfig.fromEnv(System.getenv());
        StructuredLog log = StructuredLog.stdout();
        // The only place the transport is chosen. One producer per execution environment, reused across invocations.
        KafkaSecurity security = KafkaSecurity.fromEnv(System.getenv());
        log.info("kafka.config", java.util.Map.of("bootstrap", requiredEnv("KAFKA_BOOTSTRAP_SERVERS"),
                "security", security.toString()));
        ProcessedEventPublisher publisher = KafkaProcessedEventPublisher.create(
                requiredEnv("KAFKA_BOOTSTRAP_SERVERS"), security, Duration.ofSeconds(15), log);
        return build(config, new S3ObjectStorage(s3Client(config), config.bucket()), publisher, log, Clock.systemUTC());
    }

    private static String requiredEnv(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("Missing required env var " + name);
        }
        return v.strip();
    }

    public static BatchProcessor build(LambdaConfig config, ObjectStorage storage, ProcessedEventPublisher publisher,
                                       StructuredLog log, Clock clock) {
        PhotoProcessor processor = new PhotoProcessor(config.bucket(), config.limits(), storage,
                new ImageDecoder(config.limits()), new ImageRenderer(Watermark.fromClasspath()), publisher, log, clock);
        return new BatchProcessor(processor, log);
    }

    public static S3Client s3Client(LambdaConfig config) {
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(config.region()))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .forcePathStyle(config.pathStyle());
        config.endpoint().ifPresent(builder::endpointOverride);
        if (config.emulatorAccessKey().isPresent() && config.emulatorSecretKey().isPresent()) {
            builder.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                    config.emulatorAccessKey().get(), config.emulatorSecretKey().get())));
        }
        return builder.build();
    }
}
