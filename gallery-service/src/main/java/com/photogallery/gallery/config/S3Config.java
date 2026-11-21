package com.photogallery.gallery.config;

import java.net.URI;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration
public class S3Config {

    @Bean
    AwsCredentialsProvider awsCredentialsProvider(AppProperties props) {
        AppProperties.S3 s3 = props.s3();
        if (s3.hasStaticCredentials()) {
            // Local emulator only (LocalStack "test"/"test"). Real AWS uses the default chain.
            return StaticCredentialsProvider.create(AwsBasicCredentials.create(s3.accessKey(), s3.secretKey()));
        }
        return DefaultCredentialsProvider.builder().build();
    }

    @Bean(destroyMethod = "close")
    S3Client s3Client(AppProperties props, AwsCredentialsProvider credentials) {
        AppProperties.S3 s3 = props.s3();
        var builder = S3Client.builder()
                .region(Region.of(s3.region()))
                .credentialsProvider(credentials)
                .serviceConfiguration(serviceConfig(s3));
        if (s3.endpoint() != null) {
            builder.endpointOverride(s3.endpoint());
        }
        return builder.build();
    }

    @Bean(destroyMethod = "close")
    S3Presigner s3Presigner(AppProperties props, AwsCredentialsProvider credentials) {
        AppProperties.S3 s3 = props.s3();
        var builder = S3Presigner.builder()
                .region(Region.of(s3.region()))
                .credentialsProvider(credentials)
                .serviceConfiguration(serviceConfig(s3));
        URI presignEndpoint = s3.effectivePresignEndpoint();
        if (presignEndpoint != null) {
            builder.endpointOverride(presignEndpoint);
        }
        return builder.build();
    }

    private static S3Configuration serviceConfig(AppProperties.S3 s3) {
        return S3Configuration.builder().pathStyleAccessEnabled(s3.pathStyle()).build();
    }
}
