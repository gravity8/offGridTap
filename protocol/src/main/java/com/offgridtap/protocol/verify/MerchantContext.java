package com.offgridtap.protocol.verify;

import com.offgridtap.protocol.crypto.TrustedKeys;

/** Everything the merchant phone supplies to the verifier. The library does no I/O itself. */
public final class MerchantContext {

    /** Customer and batch block list from the last sync. */
    public interface BlockList {
        boolean isBlocked(byte[] customerRef, byte[] batchId);
    }

    final TrustedKeys keys;
    final byte[] merchantRef;
    final byte[] posId;
    final Long now;
    final long lastSyncAt;
    final BlockList blockList;
    final RequestState.Lookup requests;
    final long acceptedSinceSync;
    final long offlineLimit;

    /**
     * @param now trusted time from {@link TrustedTime}, or null if there is none
     * @param lastSyncAt server time of the last sync, Unix seconds
     * @param acceptedSinceSync kobo accepted offline in the current sync window
     * @param offlineLimit this merchant's offline acceptance limit per window, kobo
     */
    public MerchantContext(TrustedKeys keys, byte[] merchantRef, byte[] posId, Long now,
            long lastSyncAt, BlockList blockList, RequestState.Lookup requests,
            long acceptedSinceSync, long offlineLimit) {
        this.keys = keys;
        this.merchantRef = merchantRef.clone();
        this.posId = posId.clone();
        this.now = now;
        this.lastSyncAt = lastSyncAt;
        this.blockList = blockList;
        this.requests = requests;
        this.acceptedSinceSync = acceptedSinceSync;
        this.offlineLimit = offlineLimit;
    }
}
