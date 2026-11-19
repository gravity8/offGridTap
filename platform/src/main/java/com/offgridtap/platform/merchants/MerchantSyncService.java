package com.offgridtap.platform.merchants;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.DeviceRequests;
import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.keys.IssuerKeys;
import com.offgridtap.platform.keys.SignedKeyList;
import com.offgridtap.platform.settlement.Alerts;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.MerchantSync;
import com.offgridtap.protocol.verify.MerchantVerifier;
import java.security.InvalidKeyException;
import java.security.interfaces.ECPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Answers a merchant POS's sync with everything its offline decisions rest on, signed by the
 * sync key: trusted time, the root-signed key list, the block list, the offline limit for the
 * new window, and a renewed credential. The request must be signed by the POS key in the
 * registry over a fresh platform nonce, so a replayed request can't create a sync record.
 */
@Service
public class MerchantSyncService {

    /**
     * A blocked batch gets no new stamps, so merchants stop accepting it 48 h after its last
     * stamp. It stays on the list that long, plus a margin for clock drift between syncs.
     */
    static final long BLOCK_ENTRY_LIFETIME_SECONDS = MerchantVerifier.STAMP_MAX_AGE_SECONDS + 3600;
    private static final int BLOCK_LIST_ALERT_SIZE = 5000;
    private static final HexFormat HEX = HexFormat.of();

    private final DeviceRequests requests;
    private final JdbcClient db;
    private final IssuerKeys issuer;
    private final SignedKeyList keyList;
    private final Alerts alerts;
    private final Clock clock;

    public MerchantSyncService(DeviceRequests requests, JdbcClient db, IssuerKeys issuer, SignedKeyList keyList,
            Alerts alerts, Clock clock) {
        this.requests = requests;
        this.db = db;
        this.issuer = issuer;
        this.keyList = keyList;
        this.alerts = alerts;
        this.clock = clock;
    }

    @Transactional
    public byte[] sync(byte[] body) {
        DeviceRequest r = requests.parseMerchantSync(body);
        CborValue.Map p = r.payload();
        if (p.entries().size() != 1 || !(p.get(0) instanceof CborValue.Bytes)
                || ((CborValue.Bytes) p.get(0)).value().length != 16) {
            throw ApiException.badRequest("MALFORMED"); // the request carries no account or limit, ever
        }
        byte[] merchantRef = ((CborValue.Bytes) p.get(0)).value();
        byte[] posId = r.deviceId();
        Optional<Map<String, Object>> m = db.sql("SELECT pos_key, revoked, offline_limit, display_name FROM merchants"
                        + " WHERE merchant_ref = ? AND pos_id = ? FOR UPDATE")
                .params(merchantRef, posId).query().listOfRows().stream().findFirst();
        if (m.isEmpty()) {
            throw ApiException.unauthorized("UNKNOWN_DEVICE");
        }
        ECPublicKey posKey;
        try {
            posKey = P256.decodePublicKey((byte[]) m.get().get("pos_key"));
        } catch (InvalidKeyException e) {
            throw new IllegalStateException("stored POS key is invalid", e);
        }
        if (!r.envelope().isSignedBy(posKey)) {
            throw ApiException.unauthorized("BAD_SIGNATURE");
        }
        requests.consumeNonce(r);
        if ((Boolean) m.get().get("revoked")) {
            throw ApiException.forbidden("MERCHANT_REVOKED");
        }

        Instant now = clock.instant();
        long limit = ((Number) m.get().get("offline_limit")).longValue();
        long seq = db.sql("SELECT COALESCE(MAX(sync_seq), 0) + 1 FROM merchant_syncs WHERE merchant_ref = ? AND pos_id = ?")
                .params(merchantRef, posId).query(Long.class).single();
        db.sql("INSERT INTO merchant_syncs (merchant_ref, pos_id, sync_seq, synced_at, offline_limit)"
                        + " VALUES (?, ?, ?, ?, ?)")
                .params(merchantRef, posId, seq, Times.sql(now), limit).update();

        Instant usableSince = now.minusSeconds(BLOCK_ENTRY_LIFETIME_SECONDS);
        List<byte[]> blockedBatches = db.sql("SELECT batch_id FROM batches WHERE status = 'BLOCKED'"
                        + " AND last_stamp_at > ? ORDER BY batch_id")
                .param(Times.sql(usableSince)).query(byte[].class).list();
        List<byte[]> blockedCustomers = db.sql("SELECT bc.customer_ref FROM blocked_customers bc"
                        + " WHERE EXISTS (SELECT 1 FROM batches b WHERE b.customer_ref = bc.customer_ref"
                        + "   AND b.last_stamp_at > ?) ORDER BY bc.customer_ref")
                .param(Times.sql(usableSince)).query(byte[].class).list();
        if (blockedBatches.size() + blockedCustomers.size() > BLOCK_LIST_ALERT_SIZE) {
            alerts.raise("BLOCK_LIST_LARGE", String.valueOf(now.getEpochSecond() / 86_400));
        }

        long t = now.getEpochSecond();
        byte[] credential = issuer.sign(Purpose.MERCHANT, MerchantCredential.body(merchantRef, posId, posKey,
                (byte[]) m.get().get("display_name"), t, t + MerchantCredential.MAX_LIFETIME_SECONDS,
                issuer.keyId(Purpose.MERCHANT))).encoded();
        return issuer.sign(Purpose.SYNC, MerchantSync.body(merchantRef, posId, r.nonce(), seq, t, limit,
                blockedCustomers, blockedBatches, keyList.envelope(), credential, issuer.keyId(Purpose.SYNC)))
                .encoded();
    }

    static String hex(byte[] b) {
        return HEX.formatHex(b);
    }
}
