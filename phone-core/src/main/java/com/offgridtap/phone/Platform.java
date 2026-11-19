package com.offgridtap.phone;

import java.io.IOException;
import java.util.List;

/**
 * The OffGridTap backend as seen from a phone. Simulator: an in-process fake. SDKs: HTTPS with
 * pinning and device-signed requests (Phase 2). Every call needs a network; none is made during
 * a payment.
 */
public interface Platform {

    /**
     * A batch the platform certified after the partner confirmed the hold, with the trusted-key
     * list (signed by the root) the phone checks it against.
     */
    final class BatchGrant {
        public final byte[] certificate;
        public final byte[] stamp;
        public final byte[] keyList;

        public BatchGrant(byte[] certificate, byte[] stamp, byte[] keyList) {
            this.certificate = certificate.clone();
            this.stamp = stamp.clone();
            this.keyList = keyList.clone();
        }
    }

    /** One claim: the bundle the merchant accepted and its acceptance record. */
    final class Claim {
        public final byte[] bundle;
        public final byte[] acceptance;

        public Claim(byte[] bundle, byte[] acceptance) {
            this.bundle = bundle.clone();
            this.acceptance = acceptance.clone();
        }
    }

    /**
     * A one-time challenge from the platform. Get it <b>before</b> creating keys: the new keys are
     * attested with it, and the batch request must use the same challenge.
     */
    byte[] challenge() throws IOException;

    /**
     * Customer: asks for a Model C batch backed by a hold of {@code amount} kobo, for keys just
     * created with {@code challenge}. The platform knows the customer from the enrolled device.
     */
    BatchGrant requestBatch(byte[] challenge, long amount, List<SingleUseKeys.CreatedKey> keys) throws IOException;

    /** Customer: a new freshness stamp, if the hold still backs the batch. */
    byte[] refreshStamp(byte[] batchId) throws IOException;

    /**
     * Customer: uploads its log (certificate, every entry, every acceptance it holds). Includes
     * a CLOSE entry when closing, which frees the unused room at once.
     */
    void uploadLog(byte[] bundle, List<byte[]> acceptances) throws IOException;

    /**
     * Merchant: sends a sync request (a {@code DeviceRequest}, endpoint MERCHANT_SYNC, signed by
     * the POS key over a fresh {@link #challenge()}) and returns the platform's signed
     * {@code MerchantSync} envelope. The phone verifies everything in it; nothing is trusted
     * because of the transport.
     */
    byte[] merchantSync(byte[] signedRequest) throws IOException;

    /** Merchant: uploads accepted claims. */
    void uploadClaims(List<Claim> claims) throws IOException;
}
