package com.photogallery.imagelambda.publish;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.junit.jupiter.api.Test;

class KafkaSecurityTest {

    private static final String PEM = load("kafka/test-ca.pem"); // public test certificate only (no private key)

    @Test
    void defaultsToPlaintextAndAddsNothing() {
        KafkaSecurity s = KafkaSecurity.fromEnv(Map.of());
        Properties p = new Properties();
        s.applyTo(p);

        assertThat(s.protocol()).isEqualTo("PLAINTEXT");
        assertThat(p).isEmpty();
    }

    @Test
    void saslSslSetsScramJaasAndPemTruststore() {
        KafkaSecurity s = KafkaSecurity.fromEnv(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SASL_SSL",
                "KAFKA_SASL_USERNAME", "image-lambda",
                "KAFKA_SASL_PASSWORD", "pa\"ss\\word",
                "KAFKA_SSL_TRUSTSTORE_PEM", PEM.replace("\n", "\\n")));   // one-line form, as in a Lambda env var
        Properties p = new Properties();
        s.applyTo(p);

        assertThat(p).containsEntry("security.protocol", "SASL_SSL")
                .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
                .containsEntry("ssl.truststore.type", "PEM")
                .containsEntry("ssl.truststore.certificates", PEM)
                .doesNotContainKey("ssl.endpoint.identification.algorithm"); // hostname verification stays on
        assertThat((String) p.get("sasl.jaas.config")).isEqualTo(
                "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"image-lambda\" "
                        + "password=\"pa\\\"ss\\\\word\";");
    }

    @Test
    void kafkaClientAcceptsTheGeneratedConfiguration() {
        // Building the producer parses the SASL JAAS config and loads the PEM trust store (no broker needed).
        KafkaSecurity s = new KafkaSecurity("SASL_SSL", "SCRAM-SHA-512", java.util.Optional.of("u"),
                java.util.Optional.of("p"), java.util.Optional.of(PEM));
        Properties p = KafkaProcessedEventPublisher.producerConfig("127.0.0.1:1", s, Duration.ofSeconds(10));

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            assertThat(producer).isNotNull();
        }
    }

    @Test
    void refusesUnsafeOrIncompleteSettings() {
        assertThatThrownBy(() -> KafkaSecurity.fromEnv(Map.of("KAFKA_SECURITY_PROTOCOL", "SASL_PLAINTEXT",
                "KAFKA_SASL_USERNAME", "u", "KAFKA_SASL_PASSWORD", "p")))
                .hasMessageContaining("unencrypted");
        assertThatThrownBy(() -> KafkaSecurity.fromEnv(Map.of("KAFKA_SECURITY_PROTOCOL", "SASL_SSL")))
                .hasMessageContaining("KAFKA_SASL_USERNAME");
        assertThatThrownBy(() -> KafkaSecurity.fromEnv(Map.of("KAFKA_SECURITY_PROTOCOL", "TLS")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaSecurity.fromEnv(Map.of("KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_PEM", "not a cert")))
                .hasMessageContaining("PEM");
        assertThatThrownBy(() -> KafkaSecurity.fromEnv(Map.of("KAFKA_SASL_MECHANISM", "PLAIN")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toStringNeverContainsThePassword() {
        KafkaSecurity s = KafkaSecurity.fromEnv(Map.of("KAFKA_SECURITY_PROTOCOL", "SASL_SSL",
                "KAFKA_SASL_USERNAME", "image-lambda", "KAFKA_SASL_PASSWORD", "s3cr3t-value"));

        assertThat(s.toString()).doesNotContain("s3cr3t-value").contains("password=***");
    }

    private static String load(String resource) {
        try (InputStream in = KafkaSecurityTest.class.getClassLoader().getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
