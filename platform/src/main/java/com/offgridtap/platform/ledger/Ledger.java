package com.offgridtap.platform.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Double-entry ledger in Postgres. Each posting moves money between accounts: lines in integer
 * kobo, positive = debit, negative = credit, summing to zero. The database enforces balance and
 * append-only too (V2 migration); this class checks first so a bug fails loudly before it reaches
 * the database.
 *
 * <p><b>Post only what the bank confirmed.</b> Requests in flight live in job tables, never here,
 * so the ledger and the bank can't drift apart during an outage.
 */
@Service
public class Ledger {

    /** Account kinds. The {@code ref} names the instance (batch, partner, merchant, customer). */
    public enum Account {
        /** Money held at the partner for one batch. */
        CUSTOMER_HOLD,
        /** The partner's side: money it ring-fenced, and where settled money returns. */
        PARTNER_SETTLEMENT,
        /** Captured for a merchant, not yet paid out. */
        MERCHANT_PAYABLE,
        /** OffGridTap's loss reserve, held at the partner. */
        LOSS_RESERVE,
        /** Owed by a customer after a reserve payout (collection is the partner's, out of scope). */
        CUSTOMER_RECEIVABLE
    }

    /** The partner's account ref. One Model C partner for now; one ref per partner later. */
    public static final String PARTNER = "partner";

    /** The loss reserve's account ref. */
    public static final String RESERVE = "main";

    public record Line(Account account, String ref, long amount) {
        public Line {
            if (amount == 0) {
                throw new IllegalArgumentException("ledger line of zero");
            }
        }
    }

    private final JdbcClient db;

    public Ledger(JdbcClient db) {
        this.db = db;
    }

    /** Moves {@code amount} from one account to another: credit {@code from}, debit {@code to}. */
    public static List<Line> move(Account from, String fromRef, Account to, String toRef, long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("move amount must be positive: " + amount);
        }
        List<Line> lines = new ArrayList<>();
        lines.add(new Line(from, fromRef, -amount));
        lines.add(new Line(to, toRef, amount));
        return lines;
    }

    /**
     * Posts one balanced transaction, once per {@code reference}. Returns the new transaction
     * ID, or empty if that reference was already posted (a retried confirmation changes nothing).
     */
    @Transactional
    public Optional<Long> post(String reference, String kind, List<Line> lines) {
        long sum = 0;
        for (Line l : lines) {
            sum = Math.addExact(sum, l.amount());
        }
        if (lines.size() < 2 || sum != 0) {
            throw new IllegalArgumentException("unbalanced posting " + reference + ": sum " + sum);
        }
        Optional<Long> id = db.sql("INSERT INTO ledger_transactions (kind, reference) VALUES (?, ?)"
                        + " ON CONFLICT (reference) DO NOTHING RETURNING transaction_id")
                .params(kind, reference).query(Long.class).optional();
        if (id.isEmpty()) {
            return Optional.empty();
        }
        for (Line l : lines) {
            db.sql("INSERT INTO ledger_lines (transaction_id, account_id, amount) VALUES (?, ?, ?)")
                    .params(id.get(), accountId(l.account(), l.ref()), l.amount()).update();
        }
        return id;
    }

    /** Debits minus credits: money currently attributed to this account. */
    public long balance(Account account, String ref) {
        return db.sql("SELECT COALESCE(SUM(l.amount), 0) FROM ledger_lines l JOIN ledger_accounts a"
                        + " ON a.account_id = l.account_id WHERE a.kind = ? AND a.ref = ?")
                .params(account.name(), ref).query(Long.class).single();
    }

    /** True if a posting with this reference exists. */
    public boolean posted(String reference) {
        return db.sql("SELECT count(*) FROM ledger_transactions WHERE reference = ?")
                .param(reference).query(Long.class).single() > 0;
    }

    private long accountId(Account account, String ref) {
        db.sql("INSERT INTO ledger_accounts (kind, ref) VALUES (?, ?) ON CONFLICT (kind, ref) DO NOTHING")
                .params(account.name(), ref).update();
        return db.sql("SELECT account_id FROM ledger_accounts WHERE kind = ? AND ref = ?")
                .params(account.name(), ref).query(Long.class).single();
    }
}
