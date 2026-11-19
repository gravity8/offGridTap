package com.offgridtap.platform.settlement;

import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.ledger.Invariants;
import com.offgridtap.platform.partner.HoldAdapter;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Compares the partner's view with ours and repairs what can be repaired safely:
 * <ul>
 *   <li>a hold with no batch behind it (issuing failed and its release was lost) is released;</li>
 *   <li>a release that died because the bank was down is queued again (idempotent by its ID);</li>
 *   <li>a batch whose hold at the bank (amount, captured, released) differs from the ledger raises
 *       RECON_MISMATCH. Nothing is "corrected" automatically: the ledger records only what the
 *       bank confirmed, so a difference means something happened that we didn't instruct (a
 *       freeze, a court order, a bank error) or a confirmation we never received.</li>
 * </ul>
 * Batches with work still in flight are skipped; they are compared on a later run.
 */
@Component
public class Reconciliation {

    private static final Logger LOG = LoggerFactory.getLogger(Reconciliation.class);
    private static final HexFormat HEX = HexFormat.of();
    /** Holds are compared while they exist at the bank, and a week beyond. */
    private static final long COMPARE_AFTER_HOLD_EXPIRY_SECONDS = 7L * 24 * 3600;

    /** What one run did. */
    public record Report(int releasesRequeued, int orphansReleased, int batchesCompared, int mismatches) {
    }

    private final JdbcClient db;
    private final HoldAdapter partner;
    private final Alerts alerts;
    private final Clock clock;
    private final SettlementProperties props;

    public Reconciliation(JdbcClient db, HoldAdapter partner, Alerts alerts, Clock clock, SettlementProperties props) {
        this.db = db;
        this.partner = partner;
        this.alerts = alerts;
        this.clock = clock;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
    public void tick() {
        if (props.workerEnabled()) {
            Report r = reconcile(clock.instant());
            LOG.info("reconciliation: {} releases requeued, {} orphan holds released, {} batches compared,"
                    + " {} mismatches", r.releasesRequeued(), r.orphansReleased(), r.batchesCompared(), r.mismatches());
        }
    }

    public Report reconcile(Instant now) {
        int requeued = db.sql("UPDATE hold_releases SET state = 'PENDING', attempts = 0, next_attempt_at = ?"
                        + " WHERE state = 'DEAD' AND last_error LIKE 'bank unavailable%'")
                .param(Times.sql(now)).update();
        int orphans;
        int compared = 0;
        int mismatches = 0;
        try {
            orphans = releaseOrphans(now);
            List<Map<String, Object>> batches = db.sql("SELECT batch_id, hold_ref, limit_kobo FROM batches b"
                            + " WHERE hold_expires_at > ?"
                            + " AND NOT EXISTS (SELECT 1 FROM settlement_jobs j WHERE j.batch_id = b.batch_id"
                            + "   AND j.kind = 'CAPTURE' AND j.state = 'PENDING')"
                            + " AND NOT EXISTS (SELECT 1 FROM hold_releases r WHERE r.batch_id = b.batch_id"
                            + "   AND r.state = 'PENDING')")
                    .param(Times.sql(now.minusSeconds(COMPARE_AFTER_HOLD_EXPIRY_SECONDS)))
                    .query().listOfRows();
            for (Map<String, Object> b : batches) {
                compared++;
                if (!matches(b)) {
                    mismatches++;
                }
            }
        } catch (HoldAdapter.PartnerUnavailable e) {
            alerts.raise("RECON_INCOMPLETE", now.toString());
            return new Report(requeued, 0, compared, mismatches);
        }
        return new Report(requeued, orphans, compared, mismatches);
    }

    /** Releases every active hold placed more than the grace period ago that no batch uses. */
    private int releaseOrphans(Instant now) throws HoldAdapter.PartnerUnavailable {
        int released = 0;
        for (HoldAdapter.Hold h : partner.holdsPlacedBefore(now.minusSeconds(props.reconcileGraceSeconds())
                .getEpochSecond())) {
            if (h.status() != HoldAdapter.Status.ACTIVE || h.outstanding() <= 0
                    || h.ref().equals(props.reserveHoldRef())) {
                continue;
            }
            boolean used = db.sql("SELECT count(*) FROM batches WHERE hold_ref = ?").param(h.ref())
                    .query(Long.class).single() > 0;
            if (used) {
                continue;
            }
            try {
                partner.release(h.ref(), h.outstanding(), "orphan-" + h.ref());
                alerts.raise("ORPHAN_HOLD_RELEASED", h.ref());
                released++;
            } catch (HoldAdapter.PartnerRefused e) {
                alerts.raise("ORPHAN_HOLD", h.ref());
            }
        }
        return released;
    }

    private boolean matches(Map<String, Object> b) throws HoldAdapter.PartnerUnavailable {
        byte[] batchId = (byte[]) b.get("batch_id");
        String ref = HEX.formatHex(batchId);
        HoldAdapter.Hold bank;
        try {
            bank = partner.check((String) b.get("hold_ref"));
        } catch (HoldAdapter.PartnerRefused e) {
            alerts.raise("RECON_MISMATCH", ref);
            return false;
        }
        // What the ledger moved out of this batch's hold, by kind (lines on the hold are negative).
        Map<String, Long> out = new java.util.HashMap<>();
        db.sql("SELECT t.kind, -SUM(l.amount) AS moved FROM ledger_lines l"
                        + " JOIN ledger_accounts a USING (account_id) JOIN ledger_transactions t USING (transaction_id)"
                        + " WHERE a.kind = 'CUSTOMER_HOLD' AND a.ref = ? GROUP BY t.kind")
                .param(ref).query((rs, i) -> out.put(rs.getString("kind"), rs.getLong("moved"))).list();
        long placed = -out.getOrDefault("HOLD_PLACED", 0L);
        long captured = out.getOrDefault(Invariants.CAPTURE, 0L);
        long released = out.getOrDefault("RELEASE", 0L);
        long limit = ((Number) b.get("limit_kobo")).longValue();
        boolean ok = bank.amount() == limit && placed == limit && bank.captured() == captured
                && bank.released() == released;
        if (!ok) {
            alerts.raise("RECON_MISMATCH", ref);
        }
        return ok;
    }
}
