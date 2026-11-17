package com.offgridtap.platform.api;

import com.offgridtap.platform.PlatformProperties;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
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
                .params(nonce, Timestamp.from(clock.instant().plusSeconds(PlatformProperties.NONCE_LIFETIME_SECONDS)))
                .update();
        return nonce;
    }

    /** True exactly once per issued, unexpired nonce. */
    public boolean consume(byte[] nonce) {
        Instant now = clock.instant();
        return db.sql("UPDATE nonces SET used_at = ? WHERE nonce = ? AND used_at IS NULL AND expires_at > ?")
                .params(Timestamp.from(now), nonce, Timestamp.from(now))
                .update() == 1;
    }
}
