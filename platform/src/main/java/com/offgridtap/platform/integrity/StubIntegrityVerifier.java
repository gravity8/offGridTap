package com.offgridtap.platform.integrity;

/**
 * Passes every request without checking anything. <b>Sandbox only</b>: the startup guard refuses
 * to start with this while production issuer keys are loaded, and every enrolment records
 * source {@code STUB} so those devices can be made to re-verify once the real check exists.
 */
public final class StubIntegrityVerifier implements IntegrityVerifier {

    @Override
    public Verdict verify(byte[] token, byte[] requestHash) {
        return new Verdict(true, source());
    }

    @Override
    public String source() {
        return "STUB";
    }
}
