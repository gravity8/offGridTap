package com.offgridtap.platform.settlement;

import com.offgridtap.platform.PlatformProperties;
import com.offgridtap.platform.api.Times;

import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.ledger.Invariants;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.ledger.Ledger.Account;
import com.offgridtap.platform.partner.HoldAdapter;
import com.offgridtap.protocol.verify.MerchantVerifier;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The capture and payout queue. Jobs live in Postgres and are taken with
 * {@code FOR UPDATE SKIP LOCKED}, so workers never share a job and nothing else has to run.
 *
 * <ul>
 *   <li><b>Only confirmed money is posted.</b> A capture or payout reaches the ledger when the
 *       bank confirms it; until then it is a pending job.</li>
 *   <li><b>Ask before retrying.</b> After a failed or timed-out call, the next attempt first asks
 *       the bank what happened (by our idempotency ID), so a capture whose answer was lost is
 *       never made twice.</li>
 *   <li><b>Backoff and dead letter.</b> Retries back off exponentially; after the last attempt
 *       the job is dead-lettered and an alert raised. A capture still pending close to its hold's
 *       expiry raises an alert too: that is how an outage becomes a real loss.</li>
 *   <li><b>Payout is separate from capture</b>, and a failed payout is its own state.</li>
 * </ul>
 */
@Component
public class SettlementWorker {

    private static final HexFormat HEX = HexFormat.of();

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final HoldAdapter partner;
    private final Ledger ledger;
    private final Claims claims;
    private final Alerts alerts;
    private final Clock clock;
    private final SettlementProperties props;

    public SettlementWorker(JdbcClient db, TransactionTemplate tx, HoldAdapter partner, Ledger ledger, Claims claims,
            Alerts alerts, Clock clock, SettlementProperties props) {
        this.db = db;
        this.tx = tx;
        this.partner = partner;
        this.ledger = ledger;
        this.claims = claims;
        this.alerts = alerts;
        this.clock = clock;
        this.props = props;
    }

    // ---- enqueueing ----

    /** A validated claim joins the capture queue (in the caller's transaction). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueCapture(Claims.Claim c) {
        claims.move(c.batchId(), c.entryNo(), c.history(), ClaimState.VALIDATED, ClaimState.CAPTURE_PENDING, "queued");
        // Due times come from the application clock, never the database's, so the worker (which
        // compares against the application clock) sees them as due.
        db.sql("INSERT INTO settlement_jobs (kind, batch_id, entry_no, history, state, next_attempt_at)"
                        + " VALUES ('CAPTURE', ?, ?, ?, 'PENDING', ?)")
                .params(c.batchId(), c.entryNo(), c.history(), Times.sql(clock.instant())).update();
    }

    /**
     * CLOSE: the batch is closed with final total T and L - T is queued for release (in the
     * caller's transaction). Only an OPEN batch closes; a blocked batch waits for the timed
     * release, and a second CLOSE upload changes nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closeBatch(byte[] batchId, long finalTotal) {
        Instant now = clock.instant();
        int closed = db.sql("UPDATE batches SET status = 'CLOSED', closed_total = ?, closed_at = ?"
                        + " WHERE batch_id = ? AND status = 'OPEN'")
                .params(finalTotal, Times.sql(now), batchId).update();
        if (closed != 1) {
            return;
        }
        long limit = db.sql("SELECT limit_kobo FROM batches WHERE batch_id = ?").param(batchId)
                .query(Long.class).single();
        if (limit - finalTotal > 0) {
            db.sql("INSERT INTO hold_releases (batch_id, reason, amount, state, next_attempt_at)"
                            + " VALUES (?, 'CLOSE', ?, 'PENDING', ?) ON CONFLICT DO NOTHING")
                    .params(batchId, limit - finalTotal, Times.sql(now)).update();
        }
    }

    // ---- running ----

    @Scheduled(fixedDelayString = "PT1S")
    public void tick() {
        if (props.workerEnabled()) {
            Instant now = clock.instant();
            drain(now);
            closeWindows(now);
            runTimedReleases(now);
            alertHoldExpiryRisk(now);
        }
    }

    /** Runs every job due at {@code now}, one transaction per job. Returns how many ran. */
    public int drain(Instant now) {
        int n = 0;
        boolean ran = true;
        while (ran) {
            ran = false;
            while (Boolean.TRUE.equals(tx.execute(s -> runOne(now)))) {
                n++;
                ran = true;
            }
            while (Boolean.TRUE.equals(tx.execute(s -> runOneRelease(now)))) {
                n++;
                ran = true;
            }
        }
        return n;
    }

    // ---- claim window ----

    /**
     * Ends the claim window of every batch whose window has passed (7 days after its CLOSE or
     * expiry, whichever came first): what is still held and not owed to a claim in flight is
     * released, and unclaimed entries are never charged. A blocked batch waits for the timed
     * release. Returns how many windows were closed.
     */
    public int closeWindows(Instant now) {
        List<byte[]> due = db.sql("SELECT batch_id FROM batches WHERE window_closed_at IS NULL AND status <> 'BLOCKED'"
                        + " AND LEAST(COALESCE(closed_at, expires_at), expires_at) < ?")
                .param(Times.sql(now.minusSeconds(PlatformProperties.CLAIM_WINDOW_SECONDS)))
                .query(byte[].class).list();
        int n = 0;
        for (byte[] batchId : due) {
            if (Boolean.TRUE.equals(tx.execute(s -> closeWindow(batchId, now)))) {
                n++;
            }
        }
        return n;
    }

    private boolean closeWindow(byte[] batchId, Instant now) {
        boolean open = db.sql("SELECT batch_id FROM batches WHERE batch_id = ? AND window_closed_at IS NULL"
                        + " AND status <> 'BLOCKED' FOR NO KEY UPDATE")
                .param(batchId).query(byte[].class).optional().isPresent();
        if (!open) {
            return false;
        }
        releaseRemainder(batchId, "WINDOW", now);
        db.sql("UPDATE batches SET window_closed_at = ?, status = CASE WHEN status = 'OPEN' THEN 'CLOSED' ELSE status END"
                        + " WHERE batch_id = ?")
                .params(Times.sql(now), batchId).update();
        return true;
    }

    // ---- timed release ----

    /** Offline use stops 48 h after the last stamp; merchants upload within 12 h after that. */
    public static final long TIMED_RELEASE_DELAY_SECONDS =
            MerchantVerifier.STAMP_MAX_AGE_SECONDS + MerchantVerifier.SYNC_MAX_AGE_SECONDS;

    /**
     * Runs the timed release of every blocked batch (released on request, or blocked by a
     * conflict) whose last stamp is 60 h old: no merchant can still accept it offline, and every
     * merchant that did has had its sync window to upload. What is still held and not owed to a
     * claim in flight is released. Claims that arrive later are paid from the reserve.
     */
    public int runTimedReleases(Instant now) {
        List<byte[]> due = db.sql("SELECT batch_id FROM batches WHERE status = 'BLOCKED' AND timed_release_at IS NULL"
                        + " AND last_stamp_at < ?")
                .param(Times.sql(now.minusSeconds(TIMED_RELEASE_DELAY_SECONDS)))
                .query(byte[].class).list();
        int n = 0;
        for (byte[] batchId : due) {
            if (Boolean.TRUE.equals(tx.execute(s -> timedRelease(batchId, now)))) {
                n++;
            }
        }
        return n;
    }

    private boolean timedRelease(byte[] batchId, Instant now) {
        boolean due = db.sql("SELECT batch_id FROM batches WHERE batch_id = ? AND status = 'BLOCKED'"
                        + " AND timed_release_at IS NULL FOR NO KEY UPDATE")
                .param(batchId).query(byte[].class).optional().isPresent();
        if (!due) {
            return false;
        }
        releaseRemainder(batchId, "TIMED", now);
        db.sql("UPDATE batches SET timed_release_at = ?, window_closed_at = COALESCE(window_closed_at, ?)"
                        + " WHERE batch_id = ?")
                .params(Times.sql(now), Times.sql(now), batchId).update();
        return true;
    }

    /**
     * Queues the release of what is still held for the batch, minus releases in flight (or dead
     * and waiting for a person) and first-history claims not yet captured. Caller holds the
     * batch row lock, which uploads take too, so no claim can slip in between.
     */
    private void releaseRemainder(byte[] batchId, String reason, Instant now) {
        long held = ledger.balance(Account.CUSTOMER_HOLD, HEX.formatHex(batchId));
        long releasing = db.sql("SELECT COALESCE(SUM(amount), 0) FROM hold_releases WHERE batch_id = ?"
                        + " AND state IN ('PENDING', 'DEAD')")
                .param(batchId).query(Long.class).single();
        long owed = db.sql("SELECT COALESCE(SUM(amount), 0) FROM claims WHERE batch_id = ? AND paid_from = 'HOLD'"
                        + " AND state IN ('VALIDATED', 'REVIEW', 'CAPTURE_PENDING', 'CAPTURE_DEAD')")
                .param(batchId).query(Long.class).single();
        long release = held - releasing - owed;
        if (release > 0) {
            db.sql("INSERT INTO hold_releases (batch_id, reason, amount, state, next_attempt_at)"
                            + " VALUES (?, ?, ?, 'PENDING', ?)")
                    .params(batchId, reason, release, Times.sql(now)).update();
        }
        if (owed > 0) {
            // Kept for claims in review or stuck at capture. If those end without a capture, the
            // money stays held until the hold expires at the bank: a person should look.
            alerts.raise("HELD_AFTER_" + reason, HEX.formatHex(batchId));
        }
    }

    /** Raises HOLD_EXPIRY_RISK for captures still pending close to their hold's expiry. */
    public void alertHoldExpiryRisk(Instant now) {
        List<String> refs = db.sql("SELECT encode(j.batch_id, 'hex') || ':' || j.entry_no || ':' || j.history"
                        + " FROM settlement_jobs j JOIN claims c USING (batch_id, entry_no, history)"
                        + " JOIN batches b ON b.batch_id = j.batch_id"
                        + " WHERE j.kind = 'CAPTURE' AND j.state = 'PENDING' AND c.paid_from = 'HOLD'"
                        + " AND b.hold_expires_at < ?")
                .param(Times.sql(now.plusSeconds(props.holdExpiryAlertSeconds())))
                .query(String.class).list();
        for (String ref : refs) {
            alerts.raise("HOLD_EXPIRY_RISK", ref);
        }
    }

    private boolean runOne(Instant now) {
        Optional<Map<String, Object>> job = db.sql("SELECT * FROM settlement_jobs WHERE state = 'PENDING'"
                        + " AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED")
                .param(Times.sql(now)).query().listOfRows().stream().findFirst();
        if (job.isEmpty()) {
            return false;
        }
        Job j = new Job(job.get());
        Claims.Claim c = claims.find(j.batchId, j.entryNo, j.history).orElseThrow();
        if ("CAPTURE".equals(j.kind)) {
            capture(j, c, now);
        } else {
            payout(j, c, now);
        }
        return true;
    }

    // ---- capture ----

    private void capture(Job j, Claims.Claim c, Instant now) {
        String holdRef = c.paidFrom() == Claims.PaidFrom.HOLD
                ? db.sql("SELECT hold_ref FROM batches WHERE batch_id = ?").param(c.batchId()).query(String.class).single()
                : props.reserveHoldRef();
        String captureId = "cap-" + j.key();
        try {
            Optional<HoldAdapter.Capture> done = j.attempts > 0 ? partner.captureStatus(captureId) : Optional.empty();
            HoldAdapter.Capture cap = done.isPresent() ? done.get() : partner.capture(holdRef, c.amount(), captureId);
            if (cap.amount() != c.amount() || !"CAPTURED".equals(cap.status())) {
                deadCapture(j, c, "bank reported a different capture");
                return;
            }
            Account from = c.paidFrom() == Claims.PaidFrom.HOLD ? Account.CUSTOMER_HOLD : Account.LOSS_RESERVE;
            String fromRef = c.paidFrom() == Claims.PaidFrom.HOLD ? HEX.formatHex(c.batchId()) : Ledger.RESERVE;
            ledger.post("capture:" + j.key(), Invariants.CAPTURE,
                    Ledger.move(from, fromRef, Account.MERCHANT_PAYABLE, HEX.formatHex(c.merchantRef()), c.amount()));
            postReceivable(c);
            claims.move(c.batchId(), c.entryNo(), c.history(), ClaimState.CAPTURE_PENDING, ClaimState.CAPTURED,
                    "bank confirmed capture");
            claims.move(c.batchId(), c.entryNo(), c.history(), ClaimState.CAPTURED, ClaimState.PAYOUT_PENDING,
                    "payout queued");
            finish(j, "DONE", null);
            db.sql("INSERT INTO settlement_jobs (kind, batch_id, entry_no, history, state, next_attempt_at)"
                            + " VALUES ('PAYOUT', ?, ?, ?, 'PENDING', ?)")
                    .params(c.batchId(), c.entryNo(), c.history(), Times.sql(now)).update();
        } catch (HoldAdapter.PartnerRefused e) {
            deadCapture(j, c, "bank refused capture");
        } catch (HoldAdapter.PartnerUnavailable e) {
            if (!retryLater(j, now, "bank unavailable")) {
                deadCapture(j, c, "bank unavailable after " + props.maxAttempts() + " attempts");
            }
        }
    }

    /**
     * A claim recorded as owed by the customer (paid from the reserve after the timed release)
     * becomes a receivable once the reserve capture is confirmed. The money the customer owes is
     * part of what the timed release returned to them, so it moves from the partner side to the
     * receivable; the reserve account keeps mirroring the bank.
     */
    private void postReceivable(Claims.Claim c) {
        Optional<byte[]> customer = db.sql("SELECT customer_ref FROM customer_receivables"
                        + " WHERE batch_id = ? AND entry_no = ? AND history = ?")
                .params(c.batchId(), c.entryNo(), c.history()).query(byte[].class).optional();
        customer.ifPresent(ref -> ledger.post("receivable:" + HEX.formatHex(c.batchId()) + ":" + c.entryNo() + ":"
                        + c.history(), "RECEIVABLE",
                Ledger.move(Account.PARTNER_SETTLEMENT, Ledger.PARTNER, Account.CUSTOMER_RECEIVABLE,
                        HEX.formatHex(ref), c.amount())));
    }

    private void deadCapture(Job j, Claims.Claim c, String why) {
        claims.move(c.batchId(), c.entryNo(), c.history(), ClaimState.CAPTURE_PENDING, ClaimState.CAPTURE_DEAD, why);
        finish(j, "DEAD", why);
        alerts.raise("CAPTURE_DEAD", j.key());
    }

    // ---- payout ----

    private void payout(Job j, Claims.Claim c, Instant now) {
        String account = db.sql("SELECT settlement_account FROM merchants WHERE merchant_ref = ? AND pos_id = ?")
                .params(c.merchantRef(), c.posId()).query(String.class).single();
        String payoutId = "pay-" + j.key();
        try {
            Optional<HoldAdapter.Payout> done = j.attempts > 0 ? partner.payoutStatus(payoutId) : Optional.empty();
            HoldAdapter.Payout p = done.isPresent() ? done.get() : partner.payout(payoutId, c.amount(), account);
            if (p.paid() && p.amount() == c.amount()) {
                ledger.post("payout:" + j.key(), "PAYOUT", Ledger.move(Account.MERCHANT_PAYABLE,
                        HEX.formatHex(c.merchantRef()), Account.PARTNER_SETTLEMENT, Ledger.PARTNER, c.amount()));
                claims.move(c.batchId(), c.entryNo(), c.history(), ClaimState.PAYOUT_PENDING, ClaimState.PAID,
                        "bank confirmed payout");
                finish(j, "DONE", null);
            } else {
                failPayout(j, c, "bank reported payout failed");
            }
        } catch (HoldAdapter.PartnerRefused e) {
            failPayout(j, c, "bank refused payout");
        } catch (HoldAdapter.PartnerUnavailable e) {
            if (!retryLater(j, now, "bank unavailable")) {
                // We don't know whether money moved: the claim stays PAYOUT_PENDING, a person looks.
                finish(j, "DEAD", "bank unavailable after " + props.maxAttempts() + " attempts");
                alerts.raise("PAYOUT_STUCK", j.key());
            }
        }
    }

    /** Captured but not paid: money stays in merchant payable; the claim never reads as paid. */
    private void failPayout(Job j, Claims.Claim c, String why) {
        claims.move(c.batchId(), c.entryNo(), c.history(), ClaimState.PAYOUT_PENDING, ClaimState.PAYOUT_FAILED, why);
        finish(j, "DONE", why);
        alerts.raise("PAYOUT_FAILED", j.key());
    }

    // ---- release ----

    private boolean runOneRelease(Instant now) {
        Optional<Map<String, Object>> row = db.sql("SELECT r.*, b.hold_ref FROM hold_releases r"
                        + " JOIN batches b USING (batch_id) WHERE r.state = 'PENDING' AND r.next_attempt_at <= ?"
                        + " ORDER BY r.next_attempt_at LIMIT 1 FOR UPDATE OF r SKIP LOCKED")
                .param(Times.sql(now)).query().listOfRows().stream().findFirst();
        if (row.isEmpty()) {
            return false;
        }
        byte[] batchId = (byte[]) row.get().get("batch_id");
        String reason = (String) row.get().get("reason");
        long amount = ((Number) row.get().get("amount")).longValue();
        int attempts = ((Number) row.get().get("attempts")).intValue();
        String key = HEX.formatHex(batchId) + ":" + reason;
        String releaseId = "rel-" + key;
        try {
            Optional<HoldAdapter.Release> done = attempts > 0 ? partner.releaseStatus(releaseId) : Optional.empty();
            HoldAdapter.Release r = done.isPresent() ? done.get()
                    : partner.release((String) row.get().get("hold_ref"), amount, releaseId);
            if (r.amount() != amount) {
                finishRelease(batchId, reason, "DEAD", "bank reported a different release");
                alerts.raise("RELEASE_DEAD", key);
                return true;
            }
            ledger.post("release:" + key, "RELEASE", Ledger.move(Account.CUSTOMER_HOLD, HEX.formatHex(batchId),
                    Account.PARTNER_SETTLEMENT, Ledger.PARTNER, amount));
            finishRelease(batchId, reason, "DONE", null);
        } catch (HoldAdapter.PartnerRefused e) {
            finishRelease(batchId, reason, "DEAD", "bank refused release");
            alerts.raise("RELEASE_DEAD", key);
        } catch (HoldAdapter.PartnerUnavailable e) {
            int next = attempts + 1;
            if (next >= props.maxAttempts()) {
                finishRelease(batchId, reason, "DEAD", "bank unavailable after " + props.maxAttempts() + " attempts");
                alerts.raise("RELEASE_DEAD", key);
            } else {
                db.sql("UPDATE hold_releases SET attempts = ?, next_attempt_at = ?, last_error = ?"
                                + " WHERE batch_id = ? AND reason = ?")
                        .params(next, Times.sql(now.plusSeconds(backoff(next))), "bank unavailable", batchId, reason)
                        .update();
            }
        }
        return true;
    }

    private void finishRelease(byte[] batchId, String reason, String state, String why) {
        db.sql("UPDATE hold_releases SET state = ?, attempts = attempts + 1, last_error = ? WHERE batch_id = ? AND reason = ?")
                .params(state, why, batchId, reason).update();
    }

    private long backoff(int attempts) {
        return Math.min(props.maxBackoffSeconds(), props.baseBackoffSeconds() << Math.min(attempts - 1, 30));
    }

    // ---- job bookkeeping ----

    /** Schedules another attempt with exponential backoff; false if attempts are used up. */
    private boolean retryLater(Job j, Instant now, String why) {
        int attempts = j.attempts + 1;
        if (attempts >= props.maxAttempts()) {
            return false;
        }
        long delay = backoff(attempts);
        db.sql("UPDATE settlement_jobs SET attempts = ?, next_attempt_at = ?, last_error = ?, updated_at = now()"
                        + " WHERE job_id = ?")
                .params(attempts, Times.sql(now.plusSeconds(delay)), why, j.id).update();
        return true;
    }

    private void finish(Job j, String state, String why) {
        db.sql("UPDATE settlement_jobs SET state = ?, attempts = attempts + 1, last_error = ?, updated_at = now()"
                        + " WHERE job_id = ?")
                .params(state, why, j.id).update();
    }

    private static final class Job {
        final long id;
        final String kind;
        final byte[] batchId;
        final int entryNo;
        final int history;
        final int attempts;

        Job(Map<String, Object> row) {
            id = ((Number) row.get("job_id")).longValue();
            kind = (String) row.get("kind");
            batchId = (byte[]) row.get("batch_id");
            entryNo = ((Number) row.get("entry_no")).intValue();
            history = ((Number) row.get("history")).intValue();
            attempts = ((Number) row.get("attempts")).intValue();
        }

        /** batch:entry:history, also our idempotency key at the bank. */
        String key() {
            return HEX.formatHex(batchId) + ":" + entryNo + ":" + history;
        }
    }
}
