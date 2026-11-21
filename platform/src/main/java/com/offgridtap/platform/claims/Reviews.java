package com.offgridtap.platform.claims;

import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.settlement.SettlementWorker;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manual review cases: one per claim in REVIEW. A person approves (the claim is validated and
 * queued for capture from where it was always going to be paid: the hold, or the reserve for a
 * late claim) or rejects (the claim ends; the customer is never charged). No UI yet.
 */
@Service
public class Reviews {

    public enum Reason { VOIDED, LATE, REVOKED_POS, OVER_LIMIT, AFTER_TIMED_RELEASE }

    public enum Decision { APPROVE, REJECT }

    /** The case is unknown, or already resolved. */
    public static final class NotOpen extends RuntimeException {
        public NotOpen() {
            super("review case is not open");
        }
    }

    private final JdbcClient db;
    private final Claims claims;
    private final SettlementWorker settlement;
    private final Clock clock;

    public Reviews(JdbcClient db, Claims claims, SettlementWorker settlement, Clock clock) {
        this.db = db;
        this.claims = claims;
        this.settlement = settlement;
        this.clock = clock;
    }

    /** Opens the case for a claim just recorded in REVIEW (in the caller's transaction). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void open(Claims.Claim c, Reason reason) {
        db.sql("INSERT INTO review_cases (batch_id, entry_no, history, reason, state, opened_at)"
                        + " VALUES (?, ?, ?, ?, 'OPEN', ?) ON CONFLICT DO NOTHING")
                .params(c.batchId(), c.entryNo(), c.history(), reason.name(), Times.sql(clock.instant()))
                .update();
    }

    /** Resolves an open case. Resolving twice fails: a decision is final. */
    @Transactional
    public void resolve(long caseId, Decision decision) {
        Optional<Map<String, Object>> row = db.sql("SELECT * FROM review_cases WHERE case_id = ? AND state = 'OPEN'"
                        + " FOR UPDATE")
                .param(caseId).query().listOfRows().stream().findFirst();
        if (row.isEmpty()) {
            throw new NotOpen();
        }
        byte[] batchId = (byte[]) row.get().get("batch_id");
        int entryNo = ((Number) row.get().get("entry_no")).intValue();
        int history = ((Number) row.get().get("history")).intValue();
        db.sql("UPDATE review_cases SET state = ?, resolved_at = ? WHERE case_id = ?")
                .params(decision == Decision.APPROVE ? "APPROVED" : "REJECTED", Times.sql(clock.instant()), caseId)
                .update();
        if (decision == Decision.APPROVE) {
            claims.move(batchId, entryNo, history, ClaimState.REVIEW, ClaimState.VALIDATED, "review " + caseId + " approved");
            settlement.enqueueCapture(claims.find(batchId, entryNo, history).orElseThrow());
        } else {
            claims.move(batchId, entryNo, history, ClaimState.REVIEW, ClaimState.REJECTED, "review " + caseId + " rejected");
            // A rejected claim is never paid, so the customer owes nothing for it: drop any
            // receivable recorded when it was ingested (e.g. a suspicious post-timed-release claim).
            db.sql("DELETE FROM customer_receivables WHERE batch_id = ? AND entry_no = ? AND history = ?")
                    .params(batchId, entryNo, history).update();
        }
    }

    /** The open case for a claim, if any. */
    public Optional<Long> openCase(byte[] batchId, int entryNo, int history) {
        return db.sql("SELECT case_id FROM review_cases WHERE batch_id = ? AND entry_no = ? AND history = ?"
                        + " AND state = 'OPEN'")
                .params(batchId, entryNo, history).query(Long.class).optional();
    }
}
