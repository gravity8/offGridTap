package com.offgridtap.platform.attest;

/** The key doesn't qualify. The message is for logs; it contains no personal data. */
public final class AttestationException extends Exception {
    public AttestationException(String message) {
        super(message);
    }

    public AttestationException(String message, Throwable cause) {
        super(message, cause);
    }
}
