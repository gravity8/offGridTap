package com.offgridtap.platform;

import com.offgridtap.platform.keys.IssuerKeys;

/**
 * Refuses to start a platform that could issue real batches without real checks: production
 * issuer keys together with the simulator attestation bypass or the integrity stub. Constructed
 * as a bean, so a violation stops the application context from starting.
 */
public final class StartupGuard {

    public StartupGuard(PlatformProperties props, IssuerKeys keys) {
        check(props.attestation(), props.integrity(), keys.environment());
    }

    static void check(PlatformProperties.AttestationMode attestation, PlatformProperties.IntegrityMode integrity,
            IssuerKeys.Environment environment) {
        if (environment != IssuerKeys.Environment.PRODUCTION) {
            return;
        }
        if (attestation == PlatformProperties.AttestationMode.SIMULATOR) {
            throw new IllegalStateException(
                    "refusing to start: simulator attestation mode with production issuer keys");
        }
        if (integrity == PlatformProperties.IntegrityMode.STUB) {
            throw new IllegalStateException(
                    "refusing to start: Play Integrity stub with production issuer keys");
        }
    }
}
