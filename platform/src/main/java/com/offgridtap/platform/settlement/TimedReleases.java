package com.offgridtap.platform.settlement;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.partner.HoldAdapter;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A customer whose phone is lost or away asks for their offline money back. They can't spend or
 * CLOSE from another device; they sign in to the partner, which vouches for them with a token.
 * The batch is blocked at once (no more stamps, so offline use stops within 48 h) and released
 * by {@link SettlementWorker#runTimedReleases} 60 h after its last stamp.
 */
@Service
public class TimedReleases {

    /** The blocked batch and when its release is due (epoch seconds). */
    public record Requested(byte[] batchId, long releaseDueAt) {
    }

    private final HoldAdapter partner;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Clock clock;

    public TimedReleases(HoldAdapter partner, JdbcClient db, TransactionTemplate tx, Clock clock) {
        this.partner = partner;
        this.db = db;
        this.tx = tx;
        this.clock = clock;
    }

    /** Blocks the customer's open batch for a timed release. Asking again returns the same answer. */
    public Requested request(String partnerToken) {
        String partnerCustomerId;
        try {
            partnerCustomerId = partner.customerForToken(partnerToken);
        } catch (HoldAdapter.PartnerRefused e) {
            throw ApiException.forbidden("PARTNER_REFUSED");
        } catch (HoldAdapter.PartnerUnavailable e) {
            throw ApiException.unavailable("PARTNER_UNAVAILABLE");
        }
        return tx.execute(s -> {
            Optional<Map<String, Object>> row = db.sql("SELECT b.batch_id,"
                            + " extract(epoch FROM b.last_stamp_at)::bigint AS last_stamp"
                            + " FROM batches b JOIN customers c USING (customer_ref)"
                            + " WHERE c.partner_customer_id = ?"
                            + " AND (b.status = 'OPEN' OR (b.status = 'BLOCKED' AND b.timed_release_at IS NULL))"
                            + " ORDER BY b.issued_at DESC LIMIT 1 FOR NO KEY UPDATE OF b")
                    .param(partnerCustomerId).query().listOfRows().stream().findFirst();
            if (row.isEmpty()) {
                throw ApiException.notFound("NO_SUCH_BATCH");
            }
            byte[] batchId = (byte[]) row.get().get("batch_id");
            db.sql("UPDATE batches SET status = 'BLOCKED', release_requested_at = COALESCE(release_requested_at, ?)"
                            + " WHERE batch_id = ?")
                    .params(Times.sql(clock.instant()), batchId).update();
            long lastStamp = ((Number) row.get().get("last_stamp")).longValue();
            return new Requested(batchId, lastStamp + SettlementWorker.TIMED_RELEASE_DELAY_SECONDS);
        });
    }
}
