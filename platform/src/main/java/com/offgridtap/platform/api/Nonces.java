package com.offgridtap.platform.api;

import com.offgridtap.platform.PlatformProperties;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * One-time server nonces: each signed request and each attestation challenge must use a fresh
 * one. Consuming is a single conditional UPDATE, so two concurrent requests can't both use it.
 */
@Component
public class Nonces {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient db;
    private final Clock clock;

    public Nonces(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public byte[] issue() {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        db.sql("INSERT INTO nonces (nonce, expires_at) VALUES (?, ?)")
                .params(nonce, Times.sql(clock.instant().plusSeconds(PlatformProperties.NONCE_LIFETIME_SECONDS)))
                .update();
        return nonce;
    }

    /** True exactly once per issued, unexpired nonce. */
    public boolean consume(byte[] nonce) {
        Instant now = clock.instant();
        return db.sql("UPDATE nonces SET used_at = ? WHERE nonce = ? AND used_at IS NULL AND expires_at > ?")
                .params(Times.sql(now), nonce, Times.sql(now))
                .update() == 1;
    }

    /**
     * Deletes expired nonces, used or not: past expiry they can never be consumed, so keeping
     * them only grows the table. Runs every 10 minutes.
     */
    @Scheduled(fixedDelayString = "PT10M")
    public int deleteExpired() {
        return db.sql("DELETE FROM nonces WHERE expires_at <= ?")
                .param(Times.sql(clock.instant()))
                .update();
    }
}
