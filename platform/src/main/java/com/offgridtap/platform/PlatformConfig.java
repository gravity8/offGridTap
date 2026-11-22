package com.offgridtap.platform;

import com.android.keyattestation.verifier.GoogleRevocationListKt;
import com.android.keyattestation.verifier.GoogleTrustAnchors;
import com.offgridtap.platform.attest.AttestationPolicy;
import com.offgridtap.platform.attest.AttestationVerifier;
import com.offgridtap.platform.attest.GoogleAttestationVerifier;
import com.offgridtap.platform.attest.SimulatorAttestationVerifier;
import com.offgridtap.platform.integrity.IntegrityVerifier;
import com.offgridtap.platform.integrity.StubIntegrityVerifier;
import com.offgridtap.platform.keys.IssuerKeys;
import com.offgridtap.platform.keys.LocalIssuerKeys;
import com.offgridtap.platform.keys.LocalRootKey;
import com.offgridtap.platform.keys.SignedKeyList;
import com.offgridtap.platform.partner.HoldAdapter;
import com.offgridtap.platform.partner.HttpHoldAdapter;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PlatformConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    IssuerKeys issuerKeys(PlatformProperties props) throws Exception {
        return LocalIssuerKeys.loadOrCreate(Path.of(props.issuerKeysFile()));
    }

    /**
     * The trusted-key list phones accept, signed by the root. Sandbox: the root key sits in a
     * gitignored file next to the issuer keys. Production: the root is offline and the list is
     * signed there; until that ceremony exists, production refuses to start here.
     */
    @Bean
    SignedKeyList signedKeyList(PlatformProperties props, IssuerKeys keys, Clock clock) throws Exception {
        if (keys.environment() != IssuerKeys.Environment.SANDBOX) {
            throw new IllegalStateException("production needs a key list signed by the offline root (not built)");
        }
        Path dir = Path.of(props.issuerKeysFile()).toAbsolutePath().getParent();
        return SignedKeyList.publish(keys, LocalRootKey.loadOrCreate(dir.resolve("root-key.properties")),
                dir.resolve("key-list.cbor"), clock);
    }

    /** Built before any endpoint can be served; throws (stopping startup) on an unsafe combination. */
    @Bean
    StartupGuard startupGuard(PlatformProperties props, IssuerKeys keys) {
        return new StartupGuard(props, keys);
    }

    @Bean
    AttestationVerifier attestationVerifier(PlatformProperties props, Clock clock, StartupGuard guard) {
        if (props.attestation() == PlatformProperties.AttestationMode.SIMULATOR) {
            return new SimulatorAttestationVerifier();
        }
        return new GoogleAttestationVerifier(GoogleTrustAnchors.INSTANCE::invoke,
                new CachedRevocationList(clock, GoogleRevocationListKt::getGoogleRevocationStatusFromWeb), clock,
                new AttestationPolicy(props.appPackage(), props.appSigningCertSha256(), clock));
    }

    @Bean
    IntegrityVerifier integrityVerifier(PlatformProperties props, StartupGuard guard) {
        if (props.integrity() == PlatformProperties.IntegrityMode.STUB) {
            return new StubIntegrityVerifier();
        }
        throw new IllegalStateException("the real Play Integrity check is not implemented yet");
    }

    @Bean
    HoldAdapter holdAdapter(PlatformProperties props,
            @org.springframework.beans.factory.annotation.Value("${offgridtap.partner-token:}") String partnerToken) {
        return new HttpHoldAdapter(props.partnerBaseUrl(), partnerToken);
    }

    /**
     * Google's attestation revocation list, refreshed hourly. Fails closed two ways: if it has
     * never been fetched, and if the last good fetch is older than {@link #MAX_AGE} — a list that
     * stale can no longer be trusted to name a revoked key, so attestation fails rather than
     * trusting a possibly-revoked device. Failed refreshes keep serving the last good list only
     * until that limit, and are retried no more than once per {@link #RETRY_AFTER} so a persistent
     * outage doesn't hammer Google under the lock on every attestation during a reconnect burst.
     */
    static final class CachedRevocationList implements Supplier<Set<String>> {
        static final Duration REFRESH_AFTER = Duration.ofHours(1);
        static final Duration RETRY_AFTER = Duration.ofMinutes(1);
        static final Duration MAX_AGE = Duration.ofHours(24);

        private final Clock clock;
        private final Supplier<Set<String>> fetch;
        private Set<String> serials;
        private Instant fetchedAt;
        private Instant lastAttemptAt;

        CachedRevocationList(Clock clock, Supplier<Set<String>> fetch) {
            this.clock = clock;
            this.fetch = fetch;
        }

        @Override
        public synchronized Set<String> get() {
            Instant now = clock.instant();
            boolean stale = serials == null || fetchedAt.plus(REFRESH_AFTER).isBefore(now);
            boolean mayRetry = lastAttemptAt == null || !lastAttemptAt.plus(RETRY_AFTER).isAfter(now);
            if (stale && mayRetry) {
                lastAttemptAt = now;
                try {
                    serials = fetch.get();
                    fetchedAt = now;
                } catch (RuntimeException e) {
                    if (serials == null) {
                        throw new IllegalStateException("revocation list unavailable", e);
                    }
                }
            }
            if (serials == null || fetchedAt.plus(MAX_AGE).isBefore(now)) {
                throw new IllegalStateException("revocation list unavailable or too old to trust");
            }
            return serials;
        }
    }
}
