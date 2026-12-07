package com.photogallery.imagelambda.publish;

import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/**
 * Kafka client security for the Lambda producer, from environment variables:
 * <ul>
 *   <li>{@code KAFKA_SECURITY_PROTOCOL}: {@code PLAINTEXT} (default: local Compose / kind), {@code SSL} or
 *       {@code SASL_SSL} (AWS: Strimzi listener with TLS + SCRAM). {@code SASL_PLAINTEXT} is refused: it would send the
 *       password unencrypted.</li>
 *   <li>{@code KAFKA_SASL_MECHANISM}: {@code SCRAM-SHA-512} (default) or {@code SCRAM-SHA-256}.</li>
 *   <li>{@code KAFKA_SASL_USERNAME} / {@code KAFKA_SASL_PASSWORD}: required for {@code SASL_SSL}.</li>
 *   <li>{@code KAFKA_SSL_TRUSTSTORE_PEM}: PEM certificate(s) of the CA that signed the broker certificates (Strimzi
 *       cluster CA). Literal {@code \n} sequences are accepted so the value fits on one line. Without it the JVM's
 *       default trust store is used, which does not trust a self-signed cluster CA.</li>
 * </ul>
 * Hostname verification stays on (Kafka's default {@code ssl.endpoint.identification.algorithm=https}): the broker
 * certificate must contain the address the client dials. {@link #toString()} never includes the password.
 */
public record KafkaSecurity(String protocol, String saslMechanism, Optional<String> username,
                            Optional<String> password, Optional<String> truststorePem) {

    private static final Set<String> PROTOCOLS = Set.of("PLAINTEXT", "SSL", "SASL_SSL");
    private static final Set<String> MECHANISMS = Set.of("SCRAM-SHA-512", "SCRAM-SHA-256");

    public static final KafkaSecurity PLAINTEXT =
            new KafkaSecurity("PLAINTEXT", "SCRAM-SHA-512", Optional.empty(), Optional.empty(), Optional.empty());

    public KafkaSecurity {
        if ("SASL_PLAINTEXT".equals(protocol)) {
            throw new IllegalArgumentException("KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT is refused: it sends the "
                    + "SASL password unencrypted; use SASL_SSL");
        }
        if (!PROTOCOLS.contains(protocol)) {
            throw new IllegalArgumentException("KAFKA_SECURITY_PROTOCOL must be one of " + PROTOCOLS + ": " + protocol);
        }
        if (!MECHANISMS.contains(saslMechanism)) {
            throw new IllegalArgumentException("KAFKA_SASL_MECHANISM must be one of " + MECHANISMS + ": " + saslMechanism);
        }
        if (protocol.equals("SASL_SSL") && (username.isEmpty() || password.isEmpty())) {
            throw new IllegalArgumentException("SASL_SSL needs KAFKA_SASL_USERNAME and KAFKA_SASL_PASSWORD");
        }
        truststorePem.ifPresent(pem -> {
            if (!pem.contains("-----BEGIN CERTIFICATE-----")) {
                throw new IllegalArgumentException("KAFKA_SSL_TRUSTSTORE_PEM does not contain a PEM certificate");
            }
        });
    }

    public static KafkaSecurity fromEnv(Map<String, String> env) {
        String protocol = get(env, "KAFKA_SECURITY_PROTOCOL").orElse("PLAINTEXT").toUpperCase();
        String mechanism = get(env, "KAFKA_SASL_MECHANISM").orElse("SCRAM-SHA-512").toUpperCase();
        return new KafkaSecurity(protocol, mechanism, get(env, "KAFKA_SASL_USERNAME"), get(env, "KAFKA_SASL_PASSWORD"),
                get(env, "KAFKA_SSL_TRUSTSTORE_PEM").map(pem -> pem.replace("\\n", "\n")));
    }

    /** Adds the security settings to producer properties. PLAINTEXT adds nothing. */
    public void applyTo(Properties p) {
        if (protocol.equals("PLAINTEXT")) {
            return;
        }
        p.put("security.protocol", protocol);
        truststorePem.ifPresent(pem -> {
            p.put("ssl.truststore.type", "PEM");
            p.put("ssl.truststore.certificates", pem);
        });
        if (protocol.equals("SASL_SSL")) {
            p.put("sasl.mechanism", saslMechanism);
            p.put("sasl.jaas.config", "org.apache.kafka.common.security.scram.ScramLoginModule required username=\""
                    + jaasEscape(username.orElseThrow()) + "\" password=\"" + jaasEscape(password.orElseThrow()) + "\";");
        }
    }

    private static String jaasEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static Optional<String> get(Map<String, String> env, String name) {
        return Optional.ofNullable(env.get(name)).map(String::strip).filter(s -> !s.isEmpty());
    }

    @Override
    public String toString() {
        return "KafkaSecurity[protocol=" + protocol + ", mechanism=" + saslMechanism + ", username="
                + username.orElse("-") + ", password=" + (password.isPresent() ? "***" : "-")
                + ", truststorePem=" + (truststorePem.isPresent() ? "set" : "-") + "]";
    }
}
