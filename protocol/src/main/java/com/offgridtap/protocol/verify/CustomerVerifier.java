package com.offgridtap.protocol.verify;

import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;

/** The customer phone's offline checks. Pure: no I/O, no clock, no logging. */
public final class CustomerVerifier {

    private CustomerVerifier() {
    }

    /** A tap-1 request that passed: show {@code credential.displayName()} and the amount. */
    public static final class VerifiedRequest {
        private final MerchantCredential credential;
        private final PaymentRequest request;

        VerifiedRequest(MerchantCredential credential, PaymentRequest request) {
            this.credential = credential;
            this.request = request;
        }

        public MerchantCredential credential() {
            return credential;
        }

        public PaymentRequest request() {
            return request;
        }
    }

    /**
     * Tap 1: is this a genuine request from an OffGridTap merchant that this batch can pay?
     *
     * @param now trusted time from {@link TrustedTime}, or null if there is none
     * @param room L minus the current running total (PENDING entries included), kobo
     * @param nextEntryNo the entry number the payment would use
     * @param keyCount n from the certificate
     */
    public static Result<VerifiedRequest> verifyRequest(byte[] tap1Bytes, TrustedKeys keys, Long now,
            long room, long nextEntryNo, int keyCount) {
        MerchantCredential credential;
        PaymentRequest request;
        try {
            Signed[] parts = PaymentBundle.decodeRequest(tap1Bytes);
            credential = MerchantCredential.decode(parts[0]);
            request = PaymentRequest.decode(parts[1]);
        } catch (InvalidMessageException e) {
            return Result.declined(Reason.MALFORMED);
        }

        ECPublicKey merchantKey = keys.keyFor(credential.issuerKeyId(), Purpose.MERCHANT);
        if (merchantKey == null || !credential.envelope().isSignedBy(merchantKey)) {
            return Result.declined(Reason.CREDENTIAL_SIGNATURE);
        }
        // Customer phones carry no merchant block list; expiry is what retires a revoked merchant.
        if (now == null) {
            return Result.declined(Reason.NO_TRUSTED_TIME);
        }
        if (now >= credential.expiresAt()) {
            return Result.declined(Reason.CREDENTIAL_EXPIRED);
        }
        if (!request.envelope().isSignedBy(credential.posKey())) {
            return Result.declined(Reason.REQUEST_SIGNATURE);
        }
        if (!Arrays.equals(request.merchantRef(), credential.merchantRef())
                || !Arrays.equals(request.posId(), credential.posId())) {
            return Result.declined(Reason.REQUEST_MISMATCH);
        }
        if (request.amount() > room) {
            return Result.declined(Reason.INSUFFICIENT_ROOM);
        }
        // Key n is kept back for CLOSE, so a payment needs entry number < n.
        if (nextEntryNo >= keyCount) {
            return Result.declined(Reason.NO_PAY_KEY_LEFT);
        }
        return Result.ok(new VerifiedRequest(credential, request));
    }

    /**
     * End of tap 2: only a genuine acceptance of exactly our entry j marks it ACCEPTED. Anything
     * else leaves it PENDING, so it goes into the next void list.
     *
     * @param credential the credential verified in tap 1 for this request
     * @param ownEntry entry j as this phone stored it
     */
    public static Result<AcceptanceRecord> verifyAcceptance(byte[] acceptanceBytes,
            MerchantCredential credential, Signed ownEntry) {
        AcceptanceRecord acceptance;
        LogEntry entry;
        try {
            acceptance = AcceptanceRecord.decode(Signed.decode(acceptanceBytes));
            entry = LogEntry.decode(ownEntry);
        } catch (InvalidMessageException e) {
            return Result.declined(Reason.MALFORMED);
        }
        if (!acceptance.envelope().isSignedBy(credential.posKey())) {
            return Result.declined(Reason.ACCEPTANCE_SIGNATURE);
        }
        if (!Arrays.equals(acceptance.entryHash(), ownEntry.hash())
                || !Arrays.equals(acceptance.batchId(), entry.batchId())
                || acceptance.entryNo() != entry.entryNo()
                || !Arrays.equals(acceptance.merchantRef(), credential.merchantRef())
                || !Arrays.equals(acceptance.posId(), credential.posId())) {
            return Result.declined(Reason.ACCEPTANCE_MISMATCH);
        }
        return Result.ok(acceptance);
    }
}
