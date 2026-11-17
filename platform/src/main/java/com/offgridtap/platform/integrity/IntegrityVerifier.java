package com.offgridtap.platform.integrity;

/**
 * Checks the Play Integrity token sent with enrolment, batch requests and stamp refreshes.
 * Called from those flows already; the real Google check is one new implementation of this
 * interface, with no change to the flows.
 */
public interface IntegrityVerifier {

    /**
     * @param token the Play Integrity token from the phone (may be empty with the stub)
     * @param requestHash SHA-256 of the signed request body the token was requested for
     */
    Verdict verify(byte[] token, byte[] requestHash);

    /** "GOOGLE" or "STUB"; stored with every enrolment. */
    String source();

    record Verdict(boolean passed, String source) {
    }
}
