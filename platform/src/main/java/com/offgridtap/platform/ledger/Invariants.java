package com.offgridtap.platform.ledger;

import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Money invariants that must hold at all times. Tests check them after every scenario;
 * reconciliation will run them on a schedule and alert on any violation.
 *
 * <ul>
 *   <li>Every ledger transaction balances.</li>
 *   <li>For every batch, the amount captured from its hold never exceeds L.</li>
 *   <li>No batch's hold account is ever negative (more captured or released than held).</li>
 * </ul>
 */
@Component
public class Invariants {

    /** Ledger transaction kind for a confirmed capture from a hold. */
    public static final String CAPTURE = "CAPTURE";

    private final JdbcClient db;

    public Invariants(JdbcClient db) {
        this.db = db;
    }

    /** Human-readable violations; empty when everything holds. Contains IDs only, no personal data. */
    public List<String> violations() {
        List<String> out = new ArrayList<>();
        for (Long tx : db.sql("SELECT transaction_id FROM ledger_lines GROUP BY transaction_id HAVING SUM(amount) <> 0")
                .query(Long.class).list()) {
            out.add("unbalanced ledger transaction " + tx);
        }
        for (String batch : db.sql("SELECT encode(b.batch_id, 'hex') FROM batches b"
                        + " JOIN ledger_accounts a ON a.kind = 'CUSTOMER_HOLD' AND a.ref = encode(b.batch_id, 'hex')"
                        + " JOIN ledger_lines l ON l.account_id = a.account_id"
                        + " JOIN ledger_transactions t ON t.transaction_id = l.transaction_id"
                        + " WHERE t.kind = ? AND l.amount < 0"
                        + " GROUP BY b.batch_id, b.limit_kobo HAVING SUM(-l.amount) > b.limit_kobo")
                .param(CAPTURE).query(String.class).list()) {
            out.add("captured more than L from batch " + batch);
        }
        for (String ref : db.sql("SELECT a.ref FROM ledger_accounts a JOIN ledger_lines l ON l.account_id = a.account_id"
                        + " WHERE a.kind = 'CUSTOMER_HOLD' GROUP BY a.ref HAVING SUM(l.amount) < 0")
                .query(String.class).list()) {
            out.add("hold account below zero for batch " + ref);
        }
        return out;
    }
}
