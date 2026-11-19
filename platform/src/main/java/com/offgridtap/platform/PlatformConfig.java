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
                new CachedRevocationList(clock), clock,
                new AttestationPolicy(props.appPackage(), props.appSigningCertSha256()));
    }

    @Bean
    IntegrityVerifier integrityVerifier(PlatformProperties props, StartupGuard guard) {
        if (props.integrity() == PlatformProperties.IntegrityMode.STUB) {
            return new StubIntegrityVerifier();
        }
        throw new IllegalStateException("the real Play Integrity check is not implemented yet");
    }

    @Bean
    HoldAdapter holdAdapter(PlatformProperties props) {
        return new HttpHoldAdapter(props.partnerBaseUrl());
    }

    /**
     * Google's attestation revocation list, refreshed hourly. Fails closed: if it has never been
     * fetched, verification fails rather than skipping the revocation check.
     */
    static final class CachedRevocationList implements Supplier<Set<String>> {
        private final Clock clock;
        private Set<String> serials;
        private Instant fetchedAt;

        CachedRevocationList(Clock clock) {
            this.clock = clock;
        }

        @Override
        public synchronized Set<String> get() {
            Instant now = clock.instant();
            if (serials == null || fetchedAt.plus(Duration.ofHours(1)).isBefore(now)) {
                try {
                    serials = GoogleRevocationListKt.getGoogleRevocationStatusFromWeb();
                    fetchedAt = now;
                } catch (RuntimeException e) {
                    if (serials == null) {
                        throw new IllegalStateException("revocation list unavailable", e);
                    }
                }
            }
            return serials;
        }
    }
}
