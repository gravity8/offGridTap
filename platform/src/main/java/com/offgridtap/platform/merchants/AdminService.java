package com.offgridtap.platform.merchants;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.partner.HoldAdapter;
import com.offgridtap.platform.settlement.SettlementProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Back-office actions (sandbox-only endpoints until there is an authenticated back office).
 * None of them can be reached from a phone or app request.
 */
@Service
public class AdminService {

    /** Allowed per-POS offline limits, kobo: ₦20,000 to ₦100,000. */
    public static final long MIN_LIMIT = 2_000_000;
    public static final long MAX_LIMIT = 10_000_000;

    private final JdbcClient db;
    private final HoldAdapter partner;
    private final SettlementProperties settlement;

    public AdminService(JdbcClient db, HoldAdapter partner, SettlementProperties settlement) {
        this.db = db;
        this.partner = partner;
        this.settlement = settlement;
    }

    /**
     * Sets a POS's offline limit; it reaches the phone at its next sync. In Model C the reserve is
     * exposed only to broken hardware and late claims, which the merchants' offline limits bound,
     * so the call refuses if total active limits would exceed the reserve's cover.
     */
    @Transactional
    public void setLimit(byte[] merchantRef, byte[] posId, long limit) {
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw ApiException.badRequest("LIMIT_OUT_OF_RANGE");
        }
        lockMerchants();
        long others = db.sql("SELECT COALESCE(SUM(offline_limit), 0) FROM merchants WHERE revoked = false"
                        + " AND NOT (merchant_ref = ? AND pos_id = ?)")
                .params(merchantRef, posId).query(Long.class).single();
        requireCover(others + limit);
        int n = db.sql("UPDATE merchants SET offline_limit = ? WHERE merchant_ref = ? AND pos_id = ?")
                .params(limit, merchantRef, posId).update();
        if (n != 1) {
            throw ApiException.notFound("NO_SUCH_MERCHANT");
        }
    }

    /** The limit a newly registered POS starts with (the column default). */
    public static final long DEFAULT_LIMIT = 5_000_000;

    /**
     * Registers a POS key with its payout account, or replaces the key and name of an existing
     * one. The payout account is set here only, never by a phone or app request, and an existing
     * POS keeps its account. A revoked POS is not revived here (that is {@link #setRevoked}). A
     * new POS must fit its default limit within the reserve's cover.
     */
    @Transactional
    public void registerMerchant(byte[] merchantRef, byte[] posId, byte[] posKey, String account, byte[] name) {
        lockMerchants();
        java.util.Optional<Boolean> revoked = db.sql("SELECT revoked FROM merchants WHERE merchant_ref = ? AND pos_id = ?")
                .params(merchantRef, posId).query(Boolean.class).optional();
        if (revoked.isPresent()) {
            if (revoked.get()) {
                throw ApiException.conflict("MERCHANT_REVOKED");
            }
            db.sql("UPDATE merchants SET pos_key = ?, display_name = ? WHERE merchant_ref = ? AND pos_id = ?")
                    .params(posKey, name, merchantRef, posId).update();
            return;
        }
        long total = db.sql("SELECT COALESCE(SUM(offline_limit), 0) FROM merchants WHERE revoked = false")
                .query(Long.class).single();
        requireCover(total + DEFAULT_LIMIT);
        db.sql("INSERT INTO merchants (merchant_ref, pos_id, pos_key, settlement_account, display_name)"
                        + " VALUES (?, ?, ?, ?, ?)")
                .params(merchantRef, posId, posKey, account, name).update();
    }

    /** Revokes a POS (refused at sync; its claims go to review) or explicitly lifts a revocation. */
    @Transactional
    public void setRevoked(byte[] merchantRef, byte[] posId, boolean revoked) {
        if (!revoked) {
            lockMerchants();
            long limit = db.sql("SELECT offline_limit FROM merchants WHERE merchant_ref = ? AND pos_id = ?")
                    .params(merchantRef, posId).query(Long.class).optional()
                    .orElseThrow(() -> ApiException.notFound("NO_SUCH_MERCHANT"));
            long others = db.sql("SELECT COALESCE(SUM(offline_limit), 0) FROM merchants WHERE revoked = false")
                    .query(Long.class).single();
            requireCover(others + limit);
        }
        int n = db.sql("UPDATE merchants SET revoked = ? WHERE merchant_ref = ? AND pos_id = ?")
                .params(revoked, merchantRef, posId).update();
        if (n != 1) {
            throw ApiException.notFound("NO_SUCH_MERCHANT");
        }
    }

    /**
     * Blocks a customer: no new batches or stamps, open batches blocked (so the timed release
     * returns the money), and the customer is named on merchants' block lists while any of their
     * batches can still be used offline. Unblocking lifts only the first; blocked batches stay
     * blocked.
     */
    @Transactional
    public void setCustomerBlocked(byte[] customerRef, boolean blocked, String reason) {
        boolean known = db.sql("SELECT count(*) FROM customers WHERE customer_ref = ?").param(customerRef)
                .query(Long.class).single() > 0;
        if (!known) {
            throw ApiException.notFound("NO_SUCH_CUSTOMER");
        }
        if (blocked) {
            db.sql("INSERT INTO blocked_customers (customer_ref, reason) VALUES (?, ?) ON CONFLICT DO NOTHING")
                    .params(customerRef, reason).update();
            db.sql("UPDATE batches SET status = 'BLOCKED' WHERE customer_ref = ? AND status = 'OPEN'")
                    .param(customerRef).update();
        } else {
            db.sql("DELETE FROM blocked_customers WHERE customer_ref = ?").param(customerRef).update();
        }
    }

    /** Serializes changes to the set of active limits, so two calls can't both fit the cover. */
    private void lockMerchants() {
        db.sql("SELECT pg_advisory_xact_lock(4242)").query().listOfRows();
    }

    private void requireCover(long totalLimits) {
        long cover;
        try {
            cover = partner.check(settlement.reserveHoldRef()).outstanding();
        } catch (HoldAdapter.PartnerRefused | HoldAdapter.PartnerUnavailable e) {
            throw ApiException.unavailable("PARTNER_UNAVAILABLE");
        }
        if (totalLimits > cover) {
            throw ApiException.conflict("RESERVE_COVER_EXCEEDED");
        }
    }
}
