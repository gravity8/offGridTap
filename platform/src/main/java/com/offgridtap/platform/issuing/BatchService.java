package com.offgridtap.platform.issuing;

import com.offgridtap.platform.api.Times;

import com.offgridtap.platform.PlatformProperties;
import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.DeviceRequests;
import com.offgridtap.platform.attest.AttestationException;
import com.offgridtap.platform.attest.AttestationPolicy;
import com.offgridtap.platform.attest.AttestationVerifier;
import com.offgridtap.platform.integrity.IntegrityVerifier;
import com.offgridtap.platform.keys.IssuerKeys;
import com.offgridtap.platform.keys.SignedKeyList;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.partner.HoldAdapter;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.Signed;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Issues Model C batches and keeps them fresh.
 *
 * <p>Order matters: attest every key → place the hold → certify only once the partner confirmed
 * the hold → release the hold if certifying fails. A retry with the same request ID returns the
 * stored answer and never places a second hold; the database allows one open batch per customer.
 */
@Service
public class BatchService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_KEYS = 32;

    private final DeviceRequests requests;
    private final AttestationVerifier attestation;
    private final IntegrityVerifier integrity;
    private final HoldAdapter partner;
    private final IssuerKeys issuer;
    private final JdbcClient db;
    private final Clock clock;
    private final PlatformProperties props;
    private final Ledger ledger;
    private final TransactionTemplate tx;
    private final SignedKeyList keyList;

    public BatchService(DeviceRequests requests, AttestationVerifier attestation, IntegrityVerifier integrity,
            HoldAdapter partner, IssuerKeys issuer, JdbcClient db, Clock clock, PlatformProperties props,
            Ledger ledger, TransactionTemplate tx, SignedKeyList keyList) {
        this.requests = requests;
        this.attestation = attestation;
        this.integrity = integrity;
        this.partner = partner;
        this.issuer = issuer;
        this.db = db;
        this.clock = clock;
        this.props = props;
        this.ledger = ledger;
        this.tx = tx;
        this.keyList = keyList;
    }

    // ---- issuing ----

    public byte[] requestBatch(byte[] body) {
        DeviceRequests.Verified v = requests.verify(body, DeviceRequest.REQUEST_BATCH);
        CborValue.Map p = v.request().payload();
        byte[] requestId = CborMaps.bytes(p, 0, 16, 16);

        Optional<byte[]> stored = claimRequest(v.deviceId(), requestId);
        if (stored.isPresent()) {
            return stored.get();
        }
        try {
            byte[] response = issue(v, p);
            db.sql("UPDATE batch_requests SET status = 'DONE', response = ? WHERE device_id = ? AND request_id = ?")
                    .params(response, v.deviceId(), requestId).update();
            return response;
        } catch (RuntimeException e) {
            db.sql("UPDATE batch_requests SET status = 'FAILED' WHERE device_id = ? AND request_id = ?")
                    .params(v.deviceId(), requestId).update();
            throw e;
        }
    }

    /**
     * Records the request ID, or returns the stored answer of an earlier identical request.
     * A request still being processed answers REQUEST_IN_PROGRESS; a failed one may be retried.
     */
    private Optional<byte[]> claimRequest(byte[] deviceId, byte[] requestId) {
        int inserted = db.sql("INSERT INTO batch_requests (device_id, request_id, status) VALUES (?, ?, 'PENDING')"
                        + " ON CONFLICT DO NOTHING")
                .params(deviceId, requestId).update();
        if (inserted == 1) {
            return Optional.empty();
        }
        Map<String, Object> row = db.sql("SELECT status, response FROM batch_requests WHERE device_id = ? AND request_id = ?")
                .params(deviceId, requestId).query().singleRow();
        switch ((String) row.get("status")) {
            case "DONE":
                return Optional.of((byte[]) row.get("response"));
            case "FAILED":
                int retried = db.sql("UPDATE batch_requests SET status = 'PENDING' WHERE device_id = ? AND request_id = ?"
                                + " AND status = 'FAILED'")
                        .params(deviceId, requestId).update();
                if (retried == 1) {
                    return Optional.empty();
                }
                throw ApiException.conflict("REQUEST_IN_PROGRESS");
            default:
                throw ApiException.conflict("REQUEST_IN_PROGRESS");
        }
    }

    private byte[] issue(DeviceRequests.Verified v, CborValue.Map p) {
        long amount = CborMaps.uint(p, 1);
        List<CborValue> keyMaps = CborMaps.array(p, 2, MAX_KEYS);
        byte[] integrityToken = CborMaps.bytesOrNull(p, 3, 0, 16 * 1024);
        if (amount == 0 || keyMaps.size() != props.keysPerBatch()) {
            throw ApiException.badRequest("MALFORMED");
        }
        if (!integrity.verify(integrityToken == null ? new byte[0] : integrityToken, v.bodyHash()).passed()) {
            throw ApiException.forbidden("INTEGRITY_FAILED");
        }

        // Every payment key: genuine hardware, single use, PIN on every use, created for this request.
        List<ECPublicKey> keys = new ArrayList<>();
        AttestationPolicy.Tier tier = AttestationPolicy.Tier.A;
        for (CborValue k : keyMaps) {
            if (!(k instanceof CborValue.Map km)) {
                throw ApiException.badRequest("MALFORMED");
            }
            try {
                AttestationVerifier.AttestedKey a = attestation.verify(CborMaps.bytesList(km, 1, 8, 8192),
                        CborMaps.bytes(km, 0, 65, 65), v.request().nonce(), AttestationPolicy.KeyKind.PAYMENT);
                keys.add(a.publicKey());
                if (a.tier() == AttestationPolicy.Tier.B) {
                    tier = AttestationPolicy.Tier.B;
                }
            } catch (AttestationException e) {
                throw ApiException.forbidden("ATTESTATION_FAILED");
            }
        }
        if (hasOpenBatch(v.customerRef())) {
            throw ApiException.conflict("BATCH_ALREADY_OPEN");
        }
        boolean blocked = db.sql("SELECT count(*) FROM blocked_customers WHERE customer_ref = ?")
                .param(v.customerRef()).query(Long.class).single() > 0
                || db.sql("SELECT count(*) FROM blocked_devices WHERE device_id = ?")
                .param(v.deviceId()).query(Long.class).single() > 0;
        if (blocked) {
            throw ApiException.forbidden("BLOCKED");
        }

        long tierLimit = tier == AttestationPolicy.Tier.A ? props.tierALimit() : props.tierALimit() / 2;
        long wanted = Math.min(amount, tierLimit);
        long now = clock.instant().getEpochSecond();
        long batchExpiry = now + PlatformProperties.BATCH_LIFETIME_SECONDS;
        // A hold that lapsed before the claim window ends would let a valid claim find no money.
        long holdExpiry = batchExpiry + PlatformProperties.CLAIM_WINDOW_SECONDS + props.holdMarginSeconds();

        String partnerCustomerId = db.sql("SELECT partner_customer_id FROM customers WHERE customer_ref = ?")
                .param(v.customerRef()).query(String.class).single();
        HoldAdapter.Hold hold;
        try {
            hold = partner.place(partnerCustomerId, wanted, holdExpiry,
                    "batch-" + HexFormat.of().formatHex(v.deviceId()) + "-"
                            + HexFormat.of().formatHex(CborMaps.bytes(p, 0, 16, 16)));
        } catch (HoldAdapter.PartnerRefused e) {
            throw ApiException.unprocessable("PARTNER_REFUSED");
        } catch (HoldAdapter.PartnerUnavailable e) {
            throw ApiException.unavailable("PARTNER_UNAVAILABLE");
        }
        if (hold.status() != HoldAdapter.Status.ACTIVE || hold.expiresAt() < holdExpiry
                || hold.outstanding() <= 0 || hold.outstanding() > wanted) {
            releaseQuietly(hold);
            throw ApiException.unprocessable("PARTNER_REFUSED");
        }

        // Certify only now that the hold is confirmed. If anything fails from here, release it.
        byte[] batchId = random(16);
        Signed cert;
        try {
            cert = issuer.sign(Purpose.BATCH, BatchCertificate.modelCBody(batchId, v.customerRef(),
                    tier == AttestationPolicy.Tier.A ? BatchCertificate.Tier.A : BatchCertificate.Tier.B,
                    hold.outstanding(), keys, now, batchExpiry, issuer.keyId(Purpose.BATCH),
                    hold.ref().getBytes(StandardCharsets.US_ASCII)));
            long limit = hold.outstanding();
            String holdRef = hold.ref();
            long holdExpiresAt = hold.expiresAt();
            // The batch row and the ledger posting of the confirmed hold commit together.
            tx.executeWithoutResult(s -> {
                db.sql("INSERT INTO batches (batch_id, customer_ref, device_id, limit_kobo, hold_ref, status, certificate,"
                                + " issued_at, expires_at, hold_expires_at, last_stamp_at)"
                                + " VALUES (?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, ?)")
                        .params(batchId, v.customerRef(), v.deviceId(), limit, holdRef, cert.encoded(),
                                Times.sql(clock.instant()), Times.sql(java.time.Instant.ofEpochSecond(batchExpiry)),
                                Times.sql(java.time.Instant.ofEpochSecond(holdExpiresAt)),
                                Times.sql(java.time.Instant.ofEpochSecond(now)))
                        .update();
                ledger.post("hold:" + HexFormat.of().formatHex(batchId), "HOLD_PLACED",
                        Ledger.move(Ledger.Account.PARTNER_SETTLEMENT, Ledger.PARTNER,
                                Ledger.Account.CUSTOMER_HOLD, HexFormat.of().formatHex(batchId), limit));
            });
        } catch (DuplicateKeyException e) {
            releaseQuietly(hold);
            throw ApiException.conflict("BATCH_ALREADY_OPEN");
        } catch (RuntimeException e) {
            releaseQuietly(hold);
            throw e;
        }
        Signed stamp = issuer.sign(Purpose.STAMP, FreshnessStamp.body(batchId, now, issuer.keyId(Purpose.STAMP)));
        return CborMaps.builder()
                .bytes(0, cert.encoded())
                .bytes(1, stamp.encoded())
                .bytes(2, keyList.envelope())
                .encode();
    }

    // ---- freshness ----

    /** A new stamp, only if the batch is open and its hold is still fully in place. */
    public byte[] refreshStamp(byte[] body) {
        DeviceRequests.Verified v = requests.verify(body, DeviceRequest.REFRESH_STAMP);
        CborValue.Map p = v.request().payload();
        byte[] batchId = CborMaps.bytes(p, 0, 16, 16);
        byte[] integrityToken = CborMaps.bytesOrNull(p, 1, 0, 16 * 1024);
        if (!integrity.verify(integrityToken == null ? new byte[0] : integrityToken, v.bodyHash()).passed()) {
            throw ApiException.forbidden("INTEGRITY_FAILED");
        }
        Map<String, Object> batch = db.sql("SELECT hold_ref, status, expires_at FROM batches"
                        + " WHERE batch_id = ? AND device_id = ?")
                .params(batchId, v.deviceId()).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("NO_SUCH_BATCH"));
        long now = clock.instant().getEpochSecond();
        long batchExpiry = ((Timestamp) batch.get("expires_at")).toInstant().getEpochSecond();
        if (!"OPEN".equals(batch.get("status")) || batchExpiry <= now) {
            throw ApiException.notFound("NO_SUCH_BATCH");
        }
        HoldAdapter.Hold hold;
        try {
            hold = partner.check((String) batch.get("hold_ref"));
        } catch (HoldAdapter.PartnerRefused e) {
            throw ApiException.conflict("HOLD_NOT_ACTIVE");
        } catch (HoldAdapter.PartnerUnavailable e) {
            throw ApiException.unavailable("PARTNER_UNAVAILABLE");
        }
        if (hold.status() != HoldAdapter.Status.ACTIVE || hold.released() > 0
                || hold.expiresAt() < batchExpiry + PlatformProperties.CLAIM_WINDOW_SECONDS) {
            throw ApiException.conflict("HOLD_NOT_ACTIVE");
        }
        // Record the stamp time before signing, and only while the batch is still open: a batch
        // blocked meanwhile (timed release, conflict) gets no stamp, so its release time holds.
        int stamped = db.sql("UPDATE batches SET last_stamp_at = ? WHERE batch_id = ? AND status = 'OPEN'")
                .params(Times.sql(java.time.Instant.ofEpochSecond(now)), batchId).update();
        if (stamped != 1) {
            throw ApiException.notFound("NO_SUCH_BATCH");
        }
        Signed stamp = issuer.sign(Purpose.STAMP, FreshnessStamp.body(batchId, now, issuer.keyId(Purpose.STAMP)));
        return CborMaps.builder().bytes(0, stamp.encoded()).encode();
    }

    // ---- helpers ----

    private boolean hasOpenBatch(byte[] customerRef) {
        return db.sql("SELECT count(*) FROM batches WHERE customer_ref = ? AND status = 'OPEN'")
                .param(customerRef).query(Long.class).single() > 0;
    }

    /** Best effort; a hold we fail to release here is found by reconciliation (Phase 3). */
    private void releaseQuietly(HoldAdapter.Hold hold) {
        try {
            if (hold.outstanding() > 0) {
                partner.release(hold.ref(), hold.outstanding(), "unissued-" + hold.ref());
            }
        } catch (HoldAdapter.PartnerRefused | HoldAdapter.PartnerUnavailable e) {
            // Reconciliation picks it up; never block the error response on it.
        }
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
