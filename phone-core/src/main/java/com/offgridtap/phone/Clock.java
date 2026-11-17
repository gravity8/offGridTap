package com.offgridtap.phone;

/**
 * Trusted time for decisions. On Android: last-sync server time plus
 * {@code SystemClock.elapsedRealtime()}, none after a reboot (see
 * {@link com.offgridtap.protocol.verify.TrustedTime}). Never the wall clock.
 */
public interface Clock {
    /** Unix seconds, or null if this phone has no trusted time (rebooted since its last sync). */
    Long trustedNow();

    /** Records the server time received at a sync; trusted time is measured from here. */
    void synced(long serverTime);

    /** Phone wall-clock time, Unix seconds. Written into entries for information only, never trusted. */
    long wallTime();
}
