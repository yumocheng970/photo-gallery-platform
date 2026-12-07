package com.photogallery.gallery.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * EKS IRSA path, offline: the Pod gets a projected web-identity token file plus AWS_ROLE_ARN /
 * AWS_WEB_IDENTITY_TOKEN_FILE. The SDK's default chain (what {@link S3Config} uses when no static keys are set) must
 * exchange that token with STS AssumeRoleWithWebIdentity. This only works when the {@code sts} module is on the class
 * path, which it was not before Phase 7 preparation. A local fake STS endpoint stands in for AWS; the same settings are
 * given as system properties instead of the environment variables EKS injects.
 */
class IrsaCredentialsTest {

    private static final String[] PROPS = {"aws.webIdentityTokenFile", "aws.roleArn", "aws.roleSessionName",
        "aws.region", "aws.endpointUrlSts"};

    @TempDir
    Path tmp;

    private HttpServer fakeSts;
    private final AtomicReference<String> stsRequest = new AtomicReference<>();

    @BeforeEach
    void startFakeSts() throws Exception {
        fakeSts = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeSts.createContext("/", exchange -> {
            stsRequest.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = """
                    <AssumeRoleWithWebIdentityResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/">
                      <AssumeRoleWithWebIdentityResult>
                        <Credentials>
                          <AccessKeyId>ASIAFAKEIRSATEST0001</AccessKeyId>
                          <SecretAccessKey>fake-secret</SecretAccessKey>
                          <SessionToken>fake-session-token</SessionToken>
                          <Expiration>2099-01-01T00:00:00Z</Expiration>
                        </Credentials>
                        <SubjectFromWebIdentityToken>system:serviceaccount:photo-gallery:gallery-service</SubjectFromWebIdentityToken>
                        <AssumedRoleUser>
                          <Arn>arn:aws:sts::123456789012:assumed-role/photo-gallery-gallery-service/test</Arn>
                          <AssumedRoleId>AROAFAKE:test</AssumedRoleId>
                        </AssumedRoleUser>
                      </AssumeRoleWithWebIdentityResult>
                      <ResponseMetadata><RequestId>fake</RequestId></ResponseMetadata>
                    </AssumeRoleWithWebIdentityResponse>""".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeSts.start();
    }

    @AfterEach
    void cleanUp() {
        fakeSts.stop(0);
        for (String p : PROPS) {
            System.clearProperty(p);
        }
    }

    @Test
    void defaultChainExchangesTheWebIdentityTokenAndPresignsWithSessionCredentials() throws Exception {
        Path token = Files.writeString(tmp.resolve("token"), "projected-service-account-jwt");
        System.setProperty("aws.webIdentityTokenFile", token.toString());
        System.setProperty("aws.roleArn", "arn:aws:iam::123456789012:role/photo-gallery-gallery-service");
        System.setProperty("aws.roleSessionName", "irsa-test");
        System.setProperty("aws.region", "us-east-1");
        System.setProperty("aws.endpointUrlSts", "http://127.0.0.1:" + fakeSts.getAddress().getPort());

        try (DefaultCredentialsProvider chain = DefaultCredentialsProvider.builder().build()) {
            AwsCredentials creds = chain.resolveCredentials();

            assertThat(creds.accessKeyId())
                    .as("credentials must come from the web-identity exchange (unset any AWS_* keys in the env)")
                    .isEqualTo("ASIAFAKEIRSATEST0001");
            assertThat(creds).isInstanceOf(AwsSessionCredentials.class);
            assertThat(stsRequest.get())
                    .contains("Action=AssumeRoleWithWebIdentity")
                    .contains("WebIdentityToken=projected-service-account-jwt")
                    .contains("RoleArn=arn%3Aaws%3Aiam%3A%3A123456789012%3Arole%2Fphoto-gallery-gallery-service");

            // Presigned URLs made with temporary credentials carry the session token (and die with the session).
            try (S3Presigner presigner = S3Presigner.builder().region(Region.US_EAST_1).credentialsProvider(chain)
                    .build()) {
                String url = presigner.presignGetObject(b -> b.signatureDuration(Duration.ofMinutes(5))
                        .getObjectRequest(g -> g.bucket("photo-gallery-test").key("processed/a/b/c/watermarked.jpg")))
                        .url().toString();
                assertThat(url).contains("X-Amz-Security-Token=fake-session-token")
                        .contains("X-Amz-Credential=ASIAFAKEIRSATEST0001");
            }
        }
    }
}
