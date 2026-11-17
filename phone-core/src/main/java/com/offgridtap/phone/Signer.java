package com.offgridtap.phone;

import java.security.GeneralSecurityException;

/** The merchant POS key (an ordinary Keystore key on Android, not single-use). */
public interface Signer {
    /** Raw low-S P-256 signature over {@code body}. */
    byte[] sign(byte[] body) throws GeneralSecurityException;
}
