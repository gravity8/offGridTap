package com.offgridtap.protocol.verify;

import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The merchant's offline decision on a tap-2 bundle: the request rules and the 12 checks from
 * docs/protocol.md. Pure: no I/O, no clock, no logging. Any failure declines; there is no
 * partial acceptance.
 *
 * <p>Nothing the customer's SDK computed is trusted: every signature, hash link and total is
 * re-checked here, and the backend re-checks all of it again.
 */
public final class MerchantVerifier {

    public static final long STAMP_MAX_AGE_SECONDS = 48L * 60 * 60;
    public static final long SYNC_MAX_AGE_SECONDS = 12L * 60 * 60;

    private MerchantVerifier() {
    }

    /** What the merchant should do with a bundle that passed. */
    public static final class Decision {
        private final boolean resend;
        private final BatchCertificate certificate;
        private final LogEntry entry;
        private final Signed storedAcceptance;

        private Decision(boolean resend, BatchCertificate certificate, LogEntry entry, Signed storedAcceptance) {
            this.resend = resend;
            this.certificate = certificate;
            this.entry = entry;
            this.storedAcceptance = storedAcceptance;
        }

        /**
         * True if this is a re-send of an entry already accepted: send back
         * {@link #storedAcceptance()} and count nothing again. False for a new acceptance: store
         * the bundle, sign an acceptance for {@link #entry()}, add its amount to the window total.
         */
        public boolean isResend() {
            return resend;
        }

        public BatchCertificate certificate() {
            return certificate;
        }

        /** Entry j, the one being paid. */
        public LogEntry entry() {
            return entry;
        }

        /** Only for a re-send. */
        public Signed storedAcceptance() {
            return storedAcceptance;
        }
    }

    public static Result<Decision> verify(byte[] bundleBytes, MerchantContext ctx) {
        // Decode everything first; malformed input never reaches a check.
        BatchCertificate cert;
        FreshnessStamp stamp;
        List<LogEntry> entries = new ArrayList<>();
        try {
            PaymentBundle bundle = PaymentBundle.decode(bundleBytes);
            cert = BatchCertificate.decode(bundle.certificate());
            stamp = FreshnessStamp.decode(bundle.stamp());
            for (Signed s : bundle.entries()) {
                entries.add(LogEntry.decode(s));
            }
        } catch (InvalidMessageException e) {
            return Result.declined(Reason.MALFORMED);
        }
        LogEntry last = entries.get(entries.size() - 1);

        // Request rule 3: an exact re-send of an entry this merchant already accepted gets the
        // stored acceptance back, without re-checking (the stamp may have aged since) and
        // without counting it again. Otherwise a dropped acceptance becomes a torn payment.
        RequestState state = last.kind() == LogEntry.Kind.PAY ? ctx.requests.find(last.requestId()) : null;
        if (state != null && state.isAccepted()
                && Arrays.equals(state.acceptedEntry().encoded(), last.envelope().encoded())) {
            return Result.ok(new Decision(true, cert, last, state.storedAcceptance()));
        }

        // 1. Certificate signed by a trusted, unrevoked batch key.
        ECPublicKey batchKey = ctx.keys.keyFor(cert.issuerKeyId(), Purpose.BATCH);
        if (batchKey == null || !cert.envelope().isSignedBy(batchKey)) {
            return Result.declined(Reason.CERT_SIGNATURE);
        }

        // 2. Time: trusted clock, recent sync, unexpired batch, fresh stamp for this batch.
        if (ctx.now == null) {
            return Result.declined(Reason.NO_TRUSTED_TIME);
        }
        long now = ctx.now;
        if (now - ctx.lastSyncAt > SYNC_MAX_AGE_SECONDS) {
            return Result.declined(Reason.MERCHANT_NOT_SYNCED);
        }
        if (now >= cert.expiresAt()) {
            return Result.declined(Reason.BATCH_EXPIRED);
        }
        if (!Arrays.equals(stamp.batchId(), cert.batchId())) {
            return Result.declined(Reason.STAMP_WRONG_BATCH);
        }
        ECPublicKey stampKey = ctx.keys.keyFor(stamp.issuerKeyId(), Purpose.STAMP);
        if (stampKey == null || !stamp.envelope().isSignedBy(stampKey)) {
            return Result.declined(Reason.STAMP_SIGNATURE);
        }
        if (now - stamp.stampedAt() > STAMP_MAX_AGE_SECONDS) {
            return Result.declined(Reason.STAMP_STALE);
        }

        // 3. Block list.
        if (ctx.blockList.isBlocked(cert.customerRef(), cert.batchId())) {
            return Result.declined(Reason.BLOCKED);
        }

        int n = cert.keyCount();
        if (entries.size() > n) {
            return Result.declined(Reason.ENTRY_NUMBERING);
        }
        long total = 0;
        boolean closed = false;
        for (int i = 0; i < entries.size(); i++) {
            LogEntry e = entries.get(i);
            long expectedNo = i + 1;

            // 4. Numbered 1..j with no gaps, same batch, key n kept for CLOSE.
            if (e.entryNo() != expectedNo) {
                return Result.declined(Reason.ENTRY_NUMBERING);
            }
            if (!Arrays.equals(e.batchId(), cert.batchId())) {
                return Result.declined(Reason.ENTRY_BATCH_MISMATCH);
            }
            if (e.kind() == LogEntry.Kind.PAY && e.entryNo() >= n) {
                return Result.declined(Reason.PAY_USES_CLOSE_KEY);
            }

            // 5. Entry i signed by key i.
            if (!e.envelope().isSignedBy(cert.keys().get(i))) {
                return Result.declined(Reason.ENTRY_SIGNATURE);
            }

            // 6. Hash chain: entry 1 links to the certificate, entry i to entry i-1.
            byte[] expectedPrev = i == 0
                    ? cert.envelope().hash()
                    : entries.get(i - 1).envelope().hash();
            if (!Arrays.equals(e.prevHash(), expectedPrev)) {
                return Result.declined(Reason.HASH_LINK);
            }

            // 7. Nothing after a CLOSE.
            if (closed) {
                return Result.declined(Reason.ENTRY_AFTER_CLOSE);
            }
            closed = e.kind() == LogEntry.Kind.CLOSE;

            // 8. Amounts and running totals.
            boolean amountOk = e.kind() == LogEntry.Kind.PAY ? e.amount() > 0 : e.amount() == 0;
            if (!amountOk) {
                return Result.declined(Reason.AMOUNT_INVALID);
            }
            try {
                total = Math.addExact(total, e.amount());
            } catch (ArithmeticException overflow) {
                return Result.declined(Reason.RUNNING_TOTAL_MISMATCH);
            }
            if (e.runningTotal() != total) {
                return Result.declined(Reason.RUNNING_TOTAL_MISMATCH);
            }

            // 9. Never above L.
            if (total > cert.limit()) {
                return Result.declined(Reason.OVER_LIMIT);
            }

            // 10. Void list: earlier entries only, ascending, no duplicates. (It changes no total
            // by construction: totals are checked above without it. Whether a voided entry was
            // ever accepted is a backend check.)
            long previous = 0;
            for (long v : e.voidList()) {
                if (v <= previous || v >= e.entryNo()) {
                    return Result.declined(Reason.VOID_LIST_INVALID);
                }
                previous = v;
            }
        }

        // 11. Entry j is a payment for an open request of this merchant, exactly as requested.
        if (last.kind() != LogEntry.Kind.PAY) {
            return Result.declined(Reason.NOT_A_PAYMENT);
        }
        if (state == null) {
            return Result.declined(Reason.REQUEST_NOT_OPEN);
        }
        if (state.isAccepted()) {
            return Result.declined(Reason.REQUEST_ALREADY_USED);
        }
        PaymentRequest req = state.request();
        if (!Arrays.equals(last.merchantRef(), ctx.merchantRef)
                || !Arrays.equals(last.posId(), ctx.posId)
                || !Arrays.equals(last.requestId(), req.requestId())
                || !Arrays.equals(last.nonce(), req.nonce())
                || last.amount() != req.amount()) {
            return Result.declined(Reason.REQUEST_MISMATCH);
        }

        // 12. Merchant's own offline acceptance limit for this sync window.
        long windowTotal;
        try {
            windowTotal = Math.addExact(ctx.acceptedSinceSync, last.amount());
        } catch (ArithmeticException overflow) {
            return Result.declined(Reason.MERCHANT_LIMIT);
        }
        if (windowTotal > ctx.offlineLimit) {
            return Result.declined(Reason.MERCHANT_LIMIT);
        }

        return Result.ok(new Decision(false, cert, last, null));
    }
}
