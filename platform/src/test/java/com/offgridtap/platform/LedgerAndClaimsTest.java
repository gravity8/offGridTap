package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.ledger.Invariants;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.ledger.Ledger.Account;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The ledger and claim rules hold in the database itself, not just in Java: tests bypass the
 * Java checks with raw SQL and expect Postgres to refuse.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class LedgerAndClaimsTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws Exception {
        Path keys = Files.createTempDirectory("offgridtap-test").resolve("secrets/issuer-keys.properties");
        r.add("offgridtap.issuer-keys-file", keys::toString);
        r.add("offgridtap.partner-base-url", () -> "http://localhost:1");
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired
    Ledger ledger;

    @Autowired
    Claims claims;

    @Autowired
    Invariants invariants;

    @Autowired
    JdbcClient db;

    @Autowired
    TransactionTemplate tx;

    @AfterEach
    void invariantsHold() {
        assertEquals(List.of(), nonSeededViolations(), "money invariants after the test");
    }

    // ---- ledger ----

    @Test
    void balancedPostingMovesMoney() {
        String batch = hex(id());
        ledger.post("hold:" + batch, "HOLD_PLACED",
                Ledger.move(Account.PARTNER_SETTLEMENT, "mock", Account.CUSTOMER_HOLD, batch, 1_000_000));
        ledger.post("capture:" + batch + ":1", Invariants.CAPTURE,
                Ledger.move(Account.CUSTOMER_HOLD, batch, Account.MERCHANT_PAYABLE, "m1", 400_000));
        assertEquals(600_000, ledger.balance(Account.CUSTOMER_HOLD, batch));
        assertEquals(400_000, ledger.balance(Account.MERCHANT_PAYABLE, "m1"));
    }

    // A retried bank confirmation must not move the money twice.
    @Test
    void sameReferenceIsPostedOnce() {
        String batch = hex(id());
        assertTrue(ledger.post("hold:" + batch, "HOLD_PLACED",
                Ledger.move(Account.PARTNER_SETTLEMENT, "mock", Account.CUSTOMER_HOLD, batch, 500)).isPresent());
        assertFalse(ledger.post("hold:" + batch, "HOLD_PLACED",
                Ledger.move(Account.PARTNER_SETTLEMENT, "mock", Account.CUSTOMER_HOLD, batch, 500)).isPresent());
        assertEquals(500, ledger.balance(Account.CUSTOMER_HOLD, batch));
    }

    @Test
    void javaRefusesAnUnbalancedPosting() {
        assertThrows(IllegalArgumentException.class, () -> ledger.post("bad:" + hex(id()), "X", List.of(
                new Ledger.Line(Account.LOSS_RESERVE, "main", 100),
                new Ledger.Line(Account.MERCHANT_PAYABLE, "m", -99))));
        assertThrows(IllegalArgumentException.class, () -> ledger.post("bad:" + hex(id()), "X", List.of(
                new Ledger.Line(Account.LOSS_RESERVE, "main", 100))));
    }

    // Even code that skips the Ledger class can't commit an unbalanced transaction.
    @Test
    void databaseRefusesAnUnbalancedTransactionAtCommit() {
        assertThrows(DataAccessException.class, () -> tx.executeWithoutResult(s -> {
            long t = db.sql("INSERT INTO ledger_transactions (kind, reference) VALUES ('X', ?) RETURNING transaction_id")
                    .param("raw:" + hex(id())).query(Long.class).single();
            long a = account("LOSS_RESERVE", "main");
            db.sql("INSERT INTO ledger_lines (transaction_id, account_id, amount) VALUES (?, ?, 100)").params(t, a).update();
        }));
        assertThrows(DataAccessException.class, () -> tx.executeWithoutResult(s ->
                db.sql("INSERT INTO ledger_transactions (kind, reference) VALUES ('X', ?)").param("empty:" + hex(id())).update()));
    }

    @Test
    void ledgerIsAppendOnly() {
        String batch = hex(id());
        ledger.post("hold:" + batch, "HOLD_PLACED",
                Ledger.move(Account.PARTNER_SETTLEMENT, "mock", Account.CUSTOMER_HOLD, batch, 700));
        assertThrows(DataAccessException.class, () -> db.sql("UPDATE ledger_lines SET amount = amount * 2").update());
        assertThrows(DataAccessException.class, () -> db.sql("DELETE FROM ledger_lines").update());
        assertThrows(DataAccessException.class, () -> db.sql("DELETE FROM ledger_transactions").update());
        assertThrows(DataAccessException.class, () -> db.sql("TRUNCATE ledger_lines CASCADE").update());
        assertEquals(700, ledger.balance(Account.CUSTOMER_HOLD, batch));
    }

    // ---- claims ----

    @Test
    void claimGoesValidatedToPaidAndEveryStepIsRecorded() {
        Claims.Claim c = newClaim(seedBatch(1_000_000));
        claims.insert(c);
        claims.move(c.batchId(), 1, 1, ClaimState.VALIDATED, ClaimState.CAPTURE_PENDING, "queued");
        claims.move(c.batchId(), 1, 1, ClaimState.CAPTURE_PENDING, ClaimState.CAPTURED, "bank confirmed");
        claims.move(c.batchId(), 1, 1, ClaimState.CAPTURED, ClaimState.PAYOUT_PENDING, "payout requested");
        claims.move(c.batchId(), 1, 1, ClaimState.PAYOUT_PENDING, ClaimState.PAID, "bank confirmed");
        assertEquals(ClaimState.PAID, claims.find(c.batchId(), 1, 1).orElseThrow().state());
        assertEquals(5L, db.sql("SELECT count(*) FROM claim_events WHERE batch_id = ?").param(c.batchId())
                .query(Long.class).single());
    }

    // A failed payout is its own state and can be retried; it never reads as paid.
    @Test
    void payoutFailureIsABranchNotAPayment() {
        Claims.Claim c = newClaim(seedBatch(1_000_000));
        claims.insert(c);
        claims.move(c.batchId(), 1, 1, ClaimState.VALIDATED, ClaimState.CAPTURE_PENDING, null);
        claims.move(c.batchId(), 1, 1, ClaimState.CAPTURE_PENDING, ClaimState.CAPTURED, null);
        claims.move(c.batchId(), 1, 1, ClaimState.CAPTURED, ClaimState.PAYOUT_PENDING, null);
        claims.move(c.batchId(), 1, 1, ClaimState.PAYOUT_PENDING, ClaimState.PAYOUT_FAILED, "invalid account");
        assertThrows(Claims.StaleState.class,
                () -> claims.move(c.batchId(), 1, 1, ClaimState.PAYOUT_FAILED, ClaimState.PAID, null));
        claims.move(c.batchId(), 1, 1, ClaimState.PAYOUT_FAILED, ClaimState.PAYOUT_PENDING, "retry");
        claims.move(c.batchId(), 1, 1, ClaimState.PAYOUT_PENDING, ClaimState.PAID, null);
    }

    // Two workers can't both move the same claim.
    @Test
    void moveIsCompareAndSet() {
        Claims.Claim c = newClaim(seedBatch(1_000_000));
        claims.insert(c);
        claims.move(c.batchId(), 1, 1, ClaimState.VALIDATED, ClaimState.CAPTURE_PENDING, "worker A");
        assertThrows(Claims.StaleState.class,
                () -> claims.move(c.batchId(), 1, 1, ClaimState.VALIDATED, ClaimState.CAPTURE_PENDING, "worker B"));
    }

    @Test
    void databaseRefusesSkippedStatesAndChangedMoneyFacts() {
        Claims.Claim c = newClaim(seedBatch(1_000_000));
        claims.insert(c);
        assertThrows(DataAccessException.class, () -> db.sql("UPDATE claims SET state = 'PAID' WHERE batch_id = ?")
                .param(c.batchId()).update());
        assertThrows(DataAccessException.class, () -> db.sql("UPDATE claims SET amount = 1 WHERE batch_id = ?")
                .param(c.batchId()).update());
        assertThrows(DataAccessException.class, () -> db.sql("DELETE FROM claims WHERE batch_id = ?")
                .param(c.batchId()).update());
        assertThrows(DataAccessException.class, () -> db.sql("INSERT INTO claims (batch_id, entry_no, amount,"
                + " merchant_ref, pos_id, entry_body_hash, acceptance, paid_from, state) VALUES (?, 2, 5, ?, ?, ?, ?,"
                + " 'HOLD', 'PAID')").params(c.batchId(), id(), id(), id(), id()).update());
    }

    // ---- invariants ----

    @Test
    void capturingMoreThanLIsReported() {
        byte[] batch = seedBatch(1_000);
        String ref = hex(batch);
        ledger.post("hold:" + ref, "HOLD_PLACED",
                Ledger.move(Account.PARTNER_SETTLEMENT, "mock", Account.CUSTOMER_HOLD, ref, 1_000));
        ledger.post("capture:" + ref + ":1", Invariants.CAPTURE,
                Ledger.move(Account.CUSTOMER_HOLD, ref, Account.MERCHANT_PAYABLE, "m", 800));
        assertEquals(List.of(), invariants.violations().stream().filter(v -> v.contains(ref)).toList());
        ledger.post("capture:" + ref + ":2", Invariants.CAPTURE,
                Ledger.move(Account.CUSTOMER_HOLD, ref, Account.MERCHANT_PAYABLE, "m", 800));
        List<String> v = invariants.violations().stream().filter(s -> s.contains(ref)).toList();
        assertTrue(v.contains("captured more than L from batch " + ref), v.toString());
        assertTrue(v.contains("hold account below zero for batch " + ref), v.toString());
        seededViolations.add(ref);
    }

    // ---- helpers ----

    /** Batches this class broke on purpose; the after-each check ignores them. */
    private static final java.util.Set<String> seededViolations = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private List<String> nonSeededViolations() {
        return invariants.violations().stream()
                .filter(v -> seededViolations.stream().noneMatch(v::contains))
                .toList();
    }

    private Claims.Claim newClaim(byte[] batchId) {
        return new Claims.Claim(batchId, 1, 1, 400_000, id(), id(), new byte[32], new byte[] {1},
                Claims.PaidFrom.HOLD, ClaimState.VALIDATED, 0);
    }

    /** A customer, device and open batch, inserted directly. */
    private byte[] seedBatch(long limit) {
        byte[] customer = id();
        byte[] device = id();
        byte[] batch = id();
        db.sql("INSERT INTO customers (customer_ref, partner_customer_id) VALUES (?, ?)").params(customer, hex(customer)).update();
        db.sql("INSERT INTO devices (device_id, customer_ref, public_key, tier, attestation_source, integrity_source)"
                + " VALUES (?, ?, ?, 'A', 'SIMULATOR', 'STUB')").params(device, customer, new byte[65]).update();
        db.sql("INSERT INTO batches (batch_id, customer_ref, device_id, limit_kobo, hold_ref, status, certificate,"
                        + " issued_at, expires_at, last_stamp_at)"
                        + " VALUES (?, ?, ?, ?, 'HOLD-x', 'OPEN', ?, now(), now() + interval '7 days', now())")
                .params(batch, customer, device, limit, new byte[] {1}).update();
        return batch;
    }

    private long account(String kind, String ref) {
        db.sql("INSERT INTO ledger_accounts (kind, ref) VALUES (?, ?) ON CONFLICT DO NOTHING").params(kind, ref).update();
        return db.sql("SELECT account_id FROM ledger_accounts WHERE kind = ? AND ref = ?").params(kind, ref)
                .query(Long.class).single();
    }

    private static byte[] id() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }
}
