package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.offgridtap.platform.PlatformProperties.AttestationMode;
import com.offgridtap.platform.PlatformProperties.IntegrityMode;
import com.offgridtap.platform.keys.IssuerKeys.Environment;
import org.junit.jupiter.api.Test;

/**
 * The deferred checks (simulator attestation, integrity stub) must never be able to issue real
 * batches: with production issuer keys the platform refuses to start.
 */
class StartupGuardTest {

    @Test
    void productionKeysWithSimulatorAttestationRefuseToStart() {
        assertThrows(IllegalStateException.class,
                () -> StartupGuard.check(AttestationMode.SIMULATOR, IntegrityMode.GOOGLE, Environment.PRODUCTION));
    }

    @Test
    void productionKeysWithIntegrityStubRefuseToStart() {
        assertThrows(IllegalStateException.class,
                () -> StartupGuard.check(AttestationMode.REQUIRED, IntegrityMode.STUB, Environment.PRODUCTION));
    }

    @Test
    void productionWithRealChecksStarts() {
        assertDoesNotThrow(() -> StartupGuard.check(AttestationMode.REQUIRED, IntegrityMode.GOOGLE, Environment.PRODUCTION));
    }

    @Test
    void sandboxMayUseBoth() {
        assertDoesNotThrow(() -> StartupGuard.check(AttestationMode.SIMULATOR, IntegrityMode.STUB, Environment.SANDBOX));
    }
}
