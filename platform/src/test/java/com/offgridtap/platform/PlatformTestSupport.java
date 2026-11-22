package com.offgridtap.platform;

import com.offgridtap.mockpartner.MockPartnerApplication;
import com.offgridtap.platform.ledger.Invariants;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Shared setup for tests that run the whole platform: real Postgres (Testcontainers on Colima),
 * the mock bank as a separate app over HTTP, and the platform on a random port. Subclasses share
 * one Spring context, so the bank and the database start once per test run.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class PlatformTestSupport {

    // One container for the whole test run, started here and never stopped by a test class
    // (Testcontainers' reaper removes it when the JVM exits). Per-class start/stop would leave
    // the cached Spring context pointing at a dead database.
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    static ConfigurableApplicationContext bankApp;
    static String bankUrl;

    // Per-run shared secrets (never committed). The simulator clients read the same system
    // properties, so every test request carries them exactly as a deployed client would.
    static final String ADMIN_TOKEN = "test-admin-" + UUID.randomUUID();
    static final String PARTNER_TOKEN = "test-partner-" + UUID.randomUUID();

    static {
        System.setProperty("offgridtap.admin-token", ADMIN_TOKEN);
        System.setProperty("mockpartner.token", PARTNER_TOKEN);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws IOException {
        if (bankApp == null) {
            // The bank shares this JVM, so it also sees the platform's application.yml.
            // Command-line arguments outrank that file: the bank gets no Flyway and a harmless
            // datasource.
            bankApp = new SpringApplicationBuilder(MockPartnerApplication.class).run(
                    "--server.port=0",
                    "--spring.application.name=mock-bank",
                    "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                    "--spring.datasource.username=" + POSTGRES.getUsername(),
                    "--spring.datasource.password=" + POSTGRES.getPassword(),
                    "--spring.flyway.enabled=false",
                    "--mockpartner.token=" + PARTNER_TOKEN);
            bankUrl = "http://localhost:" + bankApp.getEnvironment().getProperty("local.server.port");
        }
        Path keys = Files.createTempDirectory("offgridtap-test").resolve("secrets/issuer-keys.properties");
        r.add("offgridtap.admin-token", () -> ADMIN_TOKEN);
        r.add("offgridtap.partner-token", () -> PARTNER_TOKEN);
        r.add("offgridtap.partner-base-url", () -> bankUrl);
        r.add("offgridtap.issuer-keys-file", keys::toString);
        // Tests drive the settlement worker themselves, with a short retry budget.
        r.add("offgridtap.settlement.worker-enabled", () -> "false");
        r.add("offgridtap.settlement.max-attempts", () -> "3");
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient db;

    @Autowired
    com.offgridtap.platform.api.Nonces nonces;

    @Autowired
    Invariants invariants;

    /** The served key list and the root it chains to (the phones' trust anchor). */
    @Autowired
    com.offgridtap.platform.keys.SignedKeyList keyList;

    String platformUrl() {
        return "http://localhost:" + port;
    }

    static byte[] randomId() {
        UUID u = UUID.randomUUID();
        byte[] b = new byte[16];
        for (int i = 0; i < 8; i++) {
            b[i] = (byte) (u.getMostSignificantBits() >>> (8 * (7 - i)));
            b[8 + i] = (byte) (u.getLeastSignificantBits() >>> (8 * (7 - i)));
        }
        return b;
    }
}
