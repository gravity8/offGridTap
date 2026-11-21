package com.offgridtap.platform.claims;

import com.offgridtap.platform.PlatformProperties;
import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.settlement.Alerts;
import com.offgridtap.platform.settlement.SettlementProperties;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.verify.LogChecks;
import com.offgridtap.protocol.verify.Reason;
import java.security.InvalidKeyException;
import java.security.interfaces.ECPublicKey;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Takes claims from either phone and decides what is owed. Nothing the phone computed is trusted:
 * the certificate must be byte-for-byte the one we issued, the whole log is re-verified with the
 * same checks the merchant ran ({@link LogChecks}), and each acceptance must be signed by a
 * registered, unrevoked POS key over exactly that entry.
 *
 * <p>Every entry seen is stored by (batch, position, body hash) and compared at every position,
 * so a conflict is caught even where nobody claimed the conflicting entry. The first lineage seen
 * is history 1 and is paid from the hold; any other lineage is paid from the loss reserve, and
 * the batch and device are blocked.
 */
@Service
public class ClaimsEngine {

    public enum Source { CUSTOMER, MERCHANT }

    /** What one upload changed. */
    public record Outcome(int accepted, int duplicates, int refused, boolean conflict) {
    }

    private static final HexFormat HEX = HexFormat.of();

    private final JdbcClient db;
    private final Claims claims;
    private final SettlementWorker settlement;
    private final Reviews reviews;
    private final Alerts alerts;
    private final Clock clock;
    private final SettlementProperties settlementProps;

    public ClaimsEngine(JdbcClient db, Claims claims, SettlementWorker settlement, Reviews reviews, Alerts alerts,
            Clock clock, SettlementProperties settlementProps) {
        this.db = db;
        this.claims = claims;
        this.settlement = settlement;
        this.reviews = reviews;
        this.alerts = alerts;
        this.clock = clock;
        this.settlementProps = settlementProps;
    }

    /**
     * @param uploaderDevice for a customer upload, the device that sent it (must own the batch);
     *     null for a merchant upload
     */
    @Transactional
    public Outcome ingest(byte[] bundleBytes, List<byte[]> acceptances, Source source, byte[] uploaderDevice) {
        PaymentBundle bundle;
        BatchCertificate cert;
        List<LogEntry> entries = new ArrayList<>();
        try {
            bundle = PaymentBundle.decode(bundleBytes);
            cert = BatchCertificate.decode(bundle.certificate());
            for (Signed s : bundle.entries()) {
                entries.add(LogEntry.decode(s));
            }
        } catch (InvalidMessageException e) {
            throw ApiException.badRequest("MALFORMED");
        }

        // The certificate must be exactly the one we issued for this batch.
        // The row lock orders this upload against the window and timed-release jobs, which
        // compute what is still owed from the claims: no claim slips in after they counted.
        Map<String, Object> batch = db.sql("SELECT certificate, device_id, customer_ref,"
                        + " extract(epoch FROM LEAST(COALESCE(closed_at, expires_at), expires_at))::bigint AS ended,"
                        + " timed_release_at IS NOT NULL AS released,"
                        + " extract(epoch FROM release_requested_at)::bigint AS release_requested"
                        + " FROM batches WHERE batch_id = ? FOR NO KEY UPDATE")
                .param(cert.batchId()).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("NO_SUCH_BATCH"));
        if (!Arrays.equals((byte[]) batch.get("certificate"), bundle.certificate().encoded())) {
            throw ApiException.unprocessable("BAD_CERTIFICATE");
        }
        if (source == Source.CUSTOMER && !Arrays.equals((byte[]) batch.get("device_id"), uploaderDevice)) {
            throw ApiException.forbidden("NOT_YOUR_BATCH");
        }
        Reason problem = LogChecks.verify(cert, entries);
        if (problem != null) {
            throw ApiException.unprocessable("LOG_INVALID");
        }

        // Store every entry and find its lineage. Once an entry differs from history 1, it and
        // everything after it belongs to another history.
        boolean canonical = true;
        boolean conflict = false;
        int[] histories = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            Signed env = entries.get(i).envelope();
            Recorded r = record(cert.batchId(), i + 1, P256.sha256(env.body()), env.encoded(), canonical);
            histories[i] = r.history;
            if (r.conflictWithFirst) {
                conflict = true;
                markConflict(cert.batchId(), i + 1, r.firstHash, P256.sha256(env.body()));
            }
            if (r.history != 1) {
                canonical = false;
            }
        }

        byte[] customerRef = (byte[]) batch.get("customer_ref");
        recordVoids(cert.batchId(), customerRef, entries, histories);

        // The claim window ends 7 days after the batch ends (its CLOSE or its expiry, whichever first).
        long ended = ((Number) batch.get("ended")).longValue();
        boolean late = clock.instant().getEpochSecond() > ended + PlatformProperties.CLAIM_WINDOW_SECONDS;
        boolean afterTimedRelease = (Boolean) batch.get("released");
        // When the customer asked for a timed release (not a conflict block); null otherwise.
        Long releaseRequestedAt = batch.get("release_requested") == null
                ? null : ((Number) batch.get("release_requested")).longValue();

        int accepted = 0;
        int duplicates = 0;
        int refused = 0;
        for (byte[] a : acceptances) {
            Optional<Claims.Claim> found = claimFor(a, cert, entries, histories);
            if (found.isEmpty()) {
                refused++;
                continue;
            }
            Decided d = decide(found.get(), late, afterTimedRelease, releaseRequestedAt, source, customerRef);
            String flag = windowFlag(d.claim, source, bundle);
            if (flag != null && d.claim.paidFrom() == Claims.PaidFrom.RESERVE
                    && d.claim.state() == ClaimState.VALIDATED) {
                // Over the limit and the reserve would pay: a person decides.
                d = new Decided(with(d.claim, d.claim.paidFrom(), ClaimState.REVIEW), Reviews.Reason.OVER_LIMIT,
                        d.customerOwes);
            }
            if (claims.insertIfAbsent(d.claim, "uploaded by " + source.name().toLowerCase())) {
                accepted++;
                if (flag != null) {
                    flagMerchant(d.claim, flag);
                }
                if (d.customerOwes) {
                    db.sql("INSERT INTO customer_receivables (batch_id, entry_no, history, customer_ref, amount)"
                                    + " VALUES (?, ?, ?, ?, ?)")
                            .params(d.claim.batchId(), d.claim.entryNo(), d.claim.history(), customerRef,
                                    d.claim.amount())
                            .update();
                }
                if (d.claim.state() == ClaimState.VALIDATED) {
                    settlement.enqueueCapture(d.claim);
                } else {
                    reviews.open(d.claim, d.reviewReason);
                }
            } else {
                duplicates++;
            }
        }
        // A CLOSE on the first history ends the batch: release the room never used, L - T.
        LogEntry last = entries.get(entries.size() - 1);
        if (last.kind() == LogEntry.Kind.CLOSE && histories[entries.size() - 1] == 1) {
            settlement.closeBatch(cert.batchId(), last.runningTotal());
        }
        return new Outcome(accepted, duplicates, refused, conflict);
    }

    // ---- merchant limits ----

    /**
     * Checks a new claim against the merchant POS's limit for the sync window its acceptance
     * names, using the limit that sync carried (never the current setting). Returns a flag code
     * when the claim is over the limit, or when its window is impossible: a merchant upload whose
     * customer stamp was issued after the POS's next sync can't belong to the window it names.
     * Over-limit hold-funded claims still pay (it is the customer's own money, approved by the
     * customer); the merchant is flagged either way, since an honest app can't exceed its limit.
     */
    private String windowFlag(Claims.Claim c, Source source, PaymentBundle bundle) {
        // Lock this window so concurrent uploads for the same merchant are summed one at a time.
        long limit = db.sql("SELECT offline_limit FROM merchant_syncs WHERE merchant_ref = ? AND pos_id = ?"
                        + " AND sync_seq = ? FOR UPDATE")
                .params(c.merchantRef(), c.posId(), c.syncSeq()).query(Long.class).single();
        if (source == Source.MERCHANT) {
            try {
                long stampedAt = FreshnessStamp.decode(bundle.stamp()).stampedAt();
                boolean later = db.sql("SELECT count(*) FROM merchant_syncs WHERE merchant_ref = ? AND pos_id = ?"
                                + " AND sync_seq = ? AND extract(epoch FROM synced_at) < ?")
                        .params(c.merchantRef(), c.posId(), c.syncSeq() + 1, stampedAt)
                        .query(Long.class).single() > 0;
                if (later) {
                    return "MISLABELLED_WINDOW";
                }
            } catch (InvalidMessageException e) {
                // No readable stamp: the window can't be cross-checked; the limit check still runs.
            }
        }
        long total = db.sql("SELECT COALESCE(SUM(amount), 0) FROM claims WHERE merchant_ref = ? AND pos_id = ?"
                        + " AND sync_seq = ? AND NOT (batch_id = ? AND entry_no = ? AND history = ?)")
                .params(c.merchantRef(), c.posId(), c.syncSeq(), c.batchId(), c.entryNo(), c.history())
                .query(Long.class).single();
        return total + c.amount() > limit ? "OVER_LIMIT" : null;
    }

    private void flagMerchant(Claims.Claim c, String code) {
        String ref = key(c);
        db.sql("INSERT INTO merchant_flags (merchant_ref, pos_id, code, ref) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(c.merchantRef(), c.posId(), code, ref).update();
        alerts.raise("MERCHANT_" + code, ref);
    }

    // ---- review rules ----

    private record Decided(Claims.Claim claim, Reviews.Reason reviewReason, boolean customerOwes) {
        Decided(Claims.Claim claim, Reviews.Reason reviewReason) {
            this(claim, reviewReason, false);
        }
    }

    /**
     * After a timed release the hold no longer covers first-history claims: they are paid from
     * the loss reserve and the customer owes the amount (a receivable). Late claims (after the
     * window) are not: there the customer is never charged.
     */
    private Decided decide(Claims.Claim c, boolean late, boolean afterTimedRelease, Long releaseRequestedAt,
            Source source, byte[] customerRef) {
        Decided d = decide(c, late, source, customerRef);
        if (afterTimedRelease && !late && d.claim.history() == 1 && d.claim.paidFrom() == Claims.PaidFrom.HOLD) {
            // The customer pulled the hold back; the reserve now covers this claim and the customer
            // owes it. If the acceptance was made under a sync the merchant pulled AFTER the
            // customer blocked the batch, that merchant already held the block list naming this
            // batch and should have declined, so a person confirms before the reserve pays.
            boolean suspicious = releaseRequestedAt != null && acceptedAfterBlock(c, releaseRequestedAt);
            if (suspicious && d.claim.state() == ClaimState.VALIDATED) {
                return new Decided(with(d.claim, Claims.PaidFrom.RESERVE, ClaimState.REVIEW),
                        Reviews.Reason.AFTER_TIMED_RELEASE, true);
            }
            return new Decided(with(d.claim, Claims.PaidFrom.RESERVE, d.claim.state()), d.reviewReason, true);
        }
        return d;
    }

    /**
     * True if the acceptance was made under a sync the merchant obtained after the batch was
     * blocked for the timed release: by then the merchant already had the block list naming this
     * batch and should have declined, so the claim is suspicious. Both timestamps are server-set.
     */
    private boolean acceptedAfterBlock(Claims.Claim c, long releaseRequestedAt) {
        Long syncedAt = db.sql("SELECT extract(epoch FROM synced_at)::bigint FROM merchant_syncs"
                        + " WHERE merchant_ref = ? AND pos_id = ? AND sync_seq = ?")
                .params(c.merchantRef(), c.posId(), c.syncSeq()).query(Long.class).optional().orElse(null);
        return syncedAt != null && syncedAt > releaseRequestedAt;
    }

    /**
     * Which path a proven claim takes:
     * <ul>
     *   <li>acceptance from a revoked POS key → review;</li>
     *   <li>after the claim window → review, paid from the reserve if approved (the hold may
     *       already be released; the customer is not charged automatically);</li>
     *   <li>an entry the customer voided → review, unless this is the customer's own upload
     *       holding the acceptance: then the void was false, so pay and flag the customer;</li>
     *   <li>otherwise → validated, queued for capture.</li>
     * </ul>
     * (After a timed release, see the overload above.)
     */
    private Decided decide(Claims.Claim c, boolean late, Source source, byte[] customerRef) {
        if (c.state() == ClaimState.REVIEW) {
            return new Decided(c, Reviews.Reason.REVOKED_POS);
        }
        if (late) {
            return new Decided(with(c, Claims.PaidFrom.RESERVE, ClaimState.REVIEW), Reviews.Reason.LATE);
        }
        boolean voided = db.sql("SELECT count(*) FROM voided_entries WHERE batch_id = ? AND entry_no = ?")
                .params(c.batchId(), c.entryNo()).query(Long.class).single() > 0;
        if (voided && c.history() == 1) {
            if (source == Source.CUSTOMER) {
                flagCustomer(customerRef, "VOIDED_BUT_ACCEPTED", key(c));
                return new Decided(c, null);
            }
            return new Decided(with(c, c.paidFrom(), ClaimState.REVIEW), Reviews.Reason.VOIDED);
        }
        return new Decided(c, null);
    }

    private static Claims.Claim with(Claims.Claim c, Claims.PaidFrom paidFrom, ClaimState state) {
        return new Claims.Claim(c.batchId(), c.entryNo(), c.history(), c.amount(), c.merchantRef(), c.posId(),
                c.entryBodyHash(), c.acceptance(), paidFrom, state, c.syncSeq());
    }

    /**
     * Records the void lists of first-history entries. A void that names an entry already claimed
     * raises an alert (the merchant holds a real acceptance; a person should look). Many voids from
     * one customer raise VOID_RATE: a modified SDK voiding accepted payments pushes honest merchants
     * into review.
     */
    private void recordVoids(byte[] batchId, byte[] customerRef, List<LogEntry> entries, int[] histories) {
        int added = 0;
        for (int i = 0; i < entries.size(); i++) {
            if (histories[i] != 1) {
                continue;
            }
            for (long v : entries.get(i).voidList()) {
                int n = db.sql("INSERT INTO voided_entries (batch_id, entry_no, voided_by) VALUES (?, ?, ?)"
                                + " ON CONFLICT DO NOTHING")
                        .params(batchId, (int) v, i + 1).update();
                added += n;
                if (n == 1 && claims.find(batchId, (int) v, 1).isPresent()) {
                    alerts.raise("VOIDED_AFTER_CLAIM", HEX.formatHex(batchId) + ":" + v + ":1");
                }
            }
        }
        if (added > 0) {
            long voids = db.sql("SELECT count(*) FROM voided_entries v JOIN batches b USING (batch_id)"
                            + " WHERE b.customer_ref = ? AND v.seen_at > now() - interval '30 days'")
                    .param(customerRef).query(Long.class).single();
            if (voids >= settlementProps.voidAlertThreshold()) {
                alerts.raise("VOID_RATE", HEX.formatHex(customerRef));
            }
        }
    }

    private void flagCustomer(byte[] customerRef, String code, String ref) {
        db.sql("INSERT INTO customer_flags (customer_ref, code, ref) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .params(customerRef, code, ref).update();
        alerts.raise(code, ref);
    }

    private static String key(Claims.Claim c) {
        return HEX.formatHex(c.batchId()) + ":" + c.entryNo() + ":" + c.history();
    }

    // ---- entry store ----

    private record Recorded(int history, boolean conflictWithFirst, byte[] firstHash) {
    }

    /**
     * Stores one entry. If its lineage is still the first one, it competes for history 1; a
     * different body already there means a conflict. Otherwise it takes the next free history.
     * Unique keys make concurrent uploads safe: an identical body is stored once.
     */
    private Recorded record(byte[] batchId, int entryNo, byte[] bodyHash, byte[] envelope, boolean canonical) {
        for (int attempt = 0; attempt < 8; attempt++) {
            Optional<Integer> existing = db.sql("SELECT history FROM log_entries"
                            + " WHERE batch_id = ? AND entry_no = ? AND body_hash = ?")
                    .params(batchId, entryNo, bodyHash).query(Integer.class).optional();
            if (existing.isPresent()) {
                return new Recorded(existing.get(), false, null);
            }
            Optional<byte[]> first = db.sql("SELECT body_hash FROM log_entries WHERE batch_id = ? AND entry_no = ?"
                            + " AND history = 1")
                    .params(batchId, entryNo).query(byte[].class).optional();
            int history;
            if (canonical && first.isEmpty()) {
                history = 1;
            } else {
                history = Math.max(2, db.sql("SELECT COALESCE(MAX(history), 0) + 1 FROM log_entries"
                                + " WHERE batch_id = ? AND entry_no = ?")
                        .params(batchId, entryNo).query(Integer.class).single());
            }
            int inserted = db.sql("INSERT INTO log_entries (batch_id, entry_no, history, body_hash, envelope)"
                            + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(batchId, entryNo, history, bodyHash, envelope).update();
            if (inserted == 1) {
                boolean conflict = canonical && first.isPresent();
                return new Recorded(history, conflict, first.orElse(null));
            }
            // Lost a race for that history number (or the same body arrived first): look again.
        }
        throw new IllegalStateException("could not store log entry after repeated races");
    }

    private void markConflict(byte[] batchId, int entryNo, byte[] firstHash, byte[] otherHash) {
        db.sql("INSERT INTO conflicts (batch_id, entry_no, first_body_hash, other_body_hash) VALUES (?, ?, ?, ?)"
                        + " ON CONFLICT DO NOTHING")
                .params(batchId, entryNo, firstHash, otherHash).update();
        db.sql("UPDATE batches SET status = 'BLOCKED' WHERE batch_id = ? AND status <> 'BLOCKED'")
                .param(batchId).update();
        db.sql("INSERT INTO blocked_devices (device_id, reason)"
                        + " SELECT device_id, 'conflicting entries' FROM batches WHERE batch_id = ?"
                        + " ON CONFLICT DO NOTHING")
                .param(batchId).update();
    }

    // ---- acceptances ----

    /** The claim this acceptance proves, or empty if it proves nothing. */
    private Optional<Claims.Claim> claimFor(byte[] acceptanceBytes, BatchCertificate cert, List<LogEntry> entries,
            int[] histories) {
        AcceptanceRecord acc;
        try {
            acc = AcceptanceRecord.decode(Signed.decode(acceptanceBytes));
        } catch (InvalidMessageException e) {
            return Optional.empty();
        }
        int j = (int) acc.entryNo();
        if (j < 1 || j > entries.size() || !Arrays.equals(acc.batchId(), cert.batchId())) {
            return Optional.empty();
        }
        LogEntry entry = entries.get(j - 1);
        if (entry.kind() != LogEntry.Kind.PAY
                || !Arrays.equals(acc.entryHash(), entry.envelope().hash())
                || !Arrays.equals(acc.merchantRef(), entry.merchantRef())
                || !Arrays.equals(acc.posId(), entry.posId())) {
            return Optional.empty();
        }
        Optional<Map<String, Object>> pos = db.sql("SELECT pos_key, revoked FROM merchants"
                        + " WHERE merchant_ref = ? AND pos_id = ?")
                .params(acc.merchantRef(), acc.posId()).query().listOfRows().stream().findFirst();
        if (pos.isEmpty()) {
            return Optional.empty();
        }
        ECPublicKey key;
        try {
            key = P256.decodePublicKey((byte[]) pos.get().get("pos_key"));
        } catch (InvalidKeyException e) {
            return Optional.empty();
        }
        if (!acc.envelope().isSignedBy(key)) {
            return Optional.empty();
        }
        // The acceptance names the sync it was made under; a sequence we never issued is a lie.
        boolean knownSync = db.sql("SELECT count(*) FROM merchant_syncs WHERE merchant_ref = ? AND pos_id = ?"
                        + " AND sync_seq = ?")
                .params(acc.merchantRef(), acc.posId(), acc.syncSeq()).query(Long.class).single() > 0;
        if (!knownSync) {
            return Optional.empty();
        }
        // A revoked POS key still proves the merchant signed it, but a person looks first.
        ClaimState start = Boolean.TRUE.equals(pos.get().get("revoked")) ? ClaimState.REVIEW : ClaimState.VALIDATED;
        int history = histories[j - 1];
        return Optional.of(new Claims.Claim(cert.batchId(), j, history, entry.amount(), entry.merchantRef(),
                entry.posId(), P256.sha256(entry.envelope().body()), acc.envelope().encoded(),
                history == 1 ? Claims.PaidFrom.HOLD : Claims.PaidFrom.RESERVE, start, acc.syncSeq()));
    }
}
