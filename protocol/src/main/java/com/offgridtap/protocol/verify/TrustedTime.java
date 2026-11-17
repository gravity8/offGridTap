package com.offgridtap.protocol.verify;

/**
 * "Now" without trusting the phone's wall clock, which the user can set back.
 *
 * <p>now = server time received at the last sync + monotonic time elapsed since then
 * ({@code SystemClock.elapsedRealtime()} on Android). The monotonic clock restarts at boot, so a
 * reboot since the sync (detected by a changed boot count, {@code Settings.Global.BOOT_COUNT})
 * leaves the phone with no trusted time until it syncs again.
 */
public final class TrustedTime {

    private TrustedTime() {
    }

    /**
     * @param serverTimeAtSync server time from the last sync, Unix seconds
     * @param elapsedAtSyncMs monotonic clock at that sync, milliseconds
     * @param bootCountAtSync boot count at that sync
     * @param elapsedNowMs monotonic clock now, milliseconds
     * @param bootCountNow boot count now
     * @return trusted now in Unix seconds, or null if there is no trusted time
     */
    public static Long now(long serverTimeAtSync, long elapsedAtSyncMs, long bootCountAtSync,
            long elapsedNowMs, long bootCountNow) {
        if (bootCountNow != bootCountAtSync || elapsedNowMs < elapsedAtSyncMs) {
            return null;
        }
        return serverTimeAtSync + (elapsedNowMs - elapsedAtSyncMs) / 1000;
    }
}
