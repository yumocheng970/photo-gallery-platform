package com.photogallery.gallery.auth;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Seeds demo users ONLY under the {@code demo} profile. The password comes from configuration
 * ({@code DEMO_PASSWORD}); there is deliberately no default, so nothing usable is committed.
 * Idempotent (ON CONFLICT DO NOTHING), so it is safe with several replicas or restarts.
 */
@Component
@Profile("demo")
public class DemoUserSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoUserSeeder.class);

    private static final List<String[]> DEMO_USERS = List.of(
            new String[] {"alice", "PHOTOGRAPHER"},
            new String[] {"bob", "PHOTOGRAPHER"},
            new String[] {"carol", "CLIENT"},
            new String[] {"dave", "CLIENT"});

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final String demoPassword;

    public DemoUserSeeder(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, @Value("${app.demo.password:}") String demoPassword) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.demoPassword = demoPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (demoPassword == null || demoPassword.length() < 8) {
            throw new IllegalStateException("demo profile requires DEMO_PASSWORD (min 8 chars)");
        }
        for (String[] u : DEMO_USERS) {
            int inserted = jdbc.update(
                    "INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, ?, ?) ON CONFLICT (username) DO NOTHING",
                    UUID.randomUUID(), u[0], passwordEncoder.encode(demoPassword), u[1]);
            if (inserted == 1) {
                log.info("Seeded demo user '{}' ({})", u[0], u[1]);
            }
        }
    }
}
