package com.offgridtap.platform.claims;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claim rows and their state changes. Every change is a compare-and-set on the current state,
 * so two workers can't both move the same claim, and every change is recorded in the
 * append-only {@code claim_events} table.
 */
@Repository
public class Claims {

    public enum PaidFrom { HOLD, RESERVE }

    /** One claim: a position in a batch's log, for one history (a conflict gets history 2+). */
    public record Claim(byte[] batchId, int entryNo, int history, long amount, byte[] merchantRef, byte[] posId,
            byte[] entryBodyHash, byte[] acceptance, PaidFrom paidFrom, ClaimState state, long syncSeq) {
    }

    /** Someone else moved the claim first, or the move isn't allowed. */
    public static final class StaleState extends RuntimeException {
        public StaleState(String message) {
            super(message);
        }
    }

    private final JdbcClient db;

    public Claims(JdbcClient db) {
        this.db = db;
    }

    /** Records a new claim in VALIDATED or REVIEW. */
    @Transactional
    public void insert(Claim c) {
        if (!insertIfAbsent(c, "created")) {
            throw new IllegalStateException("claim already exists");
        }
    }

    /**
     * Records the claim unless one already exists for its (batch, entry, history). Returns
     * whether it was new. Safe under concurrent uploads of the same claim: exactly one wins.
     */
    @Transactional
    public boolean insertIfAbsent(Claim c, String reason) {
        if (c.state() != ClaimState.VALIDATED && c.state() != ClaimState.REVIEW) {
            throw new IllegalArgumentException("a claim starts as VALIDATED or REVIEW");
        }
        int n = db.sql("INSERT INTO claims (batch_id, entry_no, history, amount, merchant_ref, pos_id, entry_body_hash,"
                        + " acceptance, paid_from, state, sync_seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (batch_id, entry_no, history) DO NOTHING")
                .params(c.batchId(), c.entryNo(), c.history(), c.amount(), c.merchantRef(), c.posId(),
                        c.entryBodyHash(), c.acceptance(), c.paidFrom().name(), c.state().name(), c.syncSeq())
                .update();
        if (n == 1) {
            event(c.batchId(), c.entryNo(), c.history(), null, c.state(), reason);
        }
        return n == 1;
    }

    /** Every claim on a batch, in entry order. */
    public java.util.List<Claim> forBatch(byte[] batchId) {
        return db.sql("SELECT * FROM claims WHERE batch_id = ? ORDER BY entry_no, history")
                .param(batchId)
                .query((rs, i) -> new Claim(rs.getBytes("batch_id"), rs.getInt("entry_no"), rs.getInt("history"),
                        rs.getLong("amount"), rs.getBytes("merchant_ref"), rs.getBytes("pos_id"),
                        rs.getBytes("entry_body_hash"), rs.getBytes("acceptance"),
                        PaidFrom.valueOf(rs.getString("paid_from")), ClaimState.valueOf(rs.getString("state")),
                        rs.getLong("sync_seq")))
                .list();
    }

    /** Moves a claim from {@code from} to {@code to}, only if it is still in {@code from}. */
    @Transactional
    public void move(byte[] batchId, int entryNo, int history, ClaimState from, ClaimState to, String reason) {
        if (!from.canMoveTo(to)) {
            throw new StaleState("claim cannot move from " + from + " to " + to);
        }
        int n = db.sql("UPDATE claims SET state = ? WHERE batch_id = ? AND entry_no = ? AND history = ? AND state = ?")
                .params(to.name(), batchId, entryNo, history, from.name()).update();
        if (n != 1) {
            throw new StaleState("claim is no longer " + from);
        }
        event(batchId, entryNo, history, from, to, reason);
    }

    public Optional<Claim> find(byte[] batchId, int entryNo, int history) {
        return db.sql("SELECT * FROM claims WHERE batch_id = ? AND entry_no = ? AND history = ?")
                .params(batchId, entryNo, history)
                .query((rs, i) -> new Claim(rs.getBytes("batch_id"), rs.getInt("entry_no"), rs.getInt("history"),
                        rs.getLong("amount"), rs.getBytes("merchant_ref"), rs.getBytes("pos_id"),
                        rs.getBytes("entry_body_hash"), rs.getBytes("acceptance"),
                        PaidFrom.valueOf(rs.getString("paid_from")), ClaimState.valueOf(rs.getString("state")),
                        rs.getLong("sync_seq")))
                .optional();
    }

    private void event(byte[] batchId, int entryNo, int history, ClaimState from, ClaimState to, String reason) {
        db.sql("INSERT INTO claim_events (batch_id, entry_no, history, from_state, to_state, reason)"
                        + " VALUES (?, ?, ?, ?, ?, ?)")
                .params(batchId, entryNo, history, from == null ? null : from.name(), to.name(), reason)
                .update();
    }
}
