package com.offgridtap.protocol.verify;

import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.LogEntry;
import java.util.Arrays;
import java.util.List;

/**
 * Checks 4–10 of docs/protocol.md on a whole log: numbering, signatures, hash chain, CLOSE,
 * amounts and totals, the cap, void lists. Shared by the merchant phone ({@link MerchantVerifier})
 * and the backend's claims engine, so both run exactly the same rules. Pure: no I/O, no clock.
 */
public final class LogChecks {

    private LogChecks() {
    }

    /** Null if the log of entries 1..j is valid under {@code cert}; otherwise the first reason it isn't. */
    public static Reason verify(BatchCertificate cert, List<LogEntry> entries) {
        int n = cert.keyCount();
        if (entries.isEmpty() || entries.size() > n) {
            return Reason.ENTRY_NUMBERING;
        }
        long total = 0;
        boolean closed = false;
        for (int i = 0; i < entries.size(); i++) {
            LogEntry e = entries.get(i);
            long expectedNo = i + 1;

            // 4. Numbered 1..j with no gaps, same batch, key n kept for CLOSE.
            if (e.entryNo() != expectedNo) {
                return Reason.ENTRY_NUMBERING;
            }
            if (!Arrays.equals(e.batchId(), cert.batchId())) {
                return Reason.ENTRY_BATCH_MISMATCH;
            }
            if (e.kind() == LogEntry.Kind.PAY && e.entryNo() >= n) {
                return Reason.PAY_USES_CLOSE_KEY;
            }

            // 5. Entry i signed by key i.
            if (!e.envelope().isSignedBy(cert.keys().get(i))) {
                return Reason.ENTRY_SIGNATURE;
            }

            // 6. Hash chain: entry 1 links to the certificate, entry i to entry i-1.
            byte[] expectedPrev = i == 0
                    ? cert.envelope().hash()
                    : entries.get(i - 1).envelope().hash();
            if (!Arrays.equals(e.prevHash(), expectedPrev)) {
                return Reason.HASH_LINK;
            }

            // 7. Nothing after a CLOSE.
            if (closed) {
                return Reason.ENTRY_AFTER_CLOSE;
            }
            closed = e.kind() == LogEntry.Kind.CLOSE;

            // 8. Amounts and running totals.
            boolean amountOk = e.kind() == LogEntry.Kind.PAY ? e.amount() > 0 : e.amount() == 0;
            if (!amountOk) {
                return Reason.AMOUNT_INVALID;
            }
            try {
                total = Math.addExact(total, e.amount());
            } catch (ArithmeticException overflow) {
                return Reason.RUNNING_TOTAL_MISMATCH;
            }
            if (e.runningTotal() != total) {
                return Reason.RUNNING_TOTAL_MISMATCH;
            }

            // 9. Never above L.
            if (total > cert.limit()) {
                return Reason.OVER_LIMIT;
            }

            // 10. Void list: earlier entries only, ascending, no duplicates. (It changes no total
            // by construction: totals are checked above without it. Whether a voided entry was
            // ever accepted is a backend check.)
            long previous = 0;
            for (long v : e.voidList()) {
                if (v <= previous || v >= e.entryNo()) {
                    return Reason.VOID_LIST_INVALID;
                }
                previous = v;
            }
        }
        return null;
    }
}
