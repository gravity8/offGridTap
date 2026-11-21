package com.offgridtap.platform.issuing;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.DeviceRequests;
import com.offgridtap.platform.attest.AttestationException;
import com.offgridtap.platform.attest.AttestationPolicy;
import com.offgridtap.platform.attest.AttestationVerifier;
import com.offgridtap.platform.integrity.IntegrityVerifier;
import com.offgridtap.platform.partner.HoldAdapter;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.message.DeviceRequest;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Enrols a phone: proves its device key is a genuine hardware key from the genuine app, that the
 * phone holds it, that the app passes integrity checks, and who the customer is (by the token
 * from the partner's own login). Records where each verdict came from.
 */
@Service
public class EnrolmentService {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** The most devices one customer (BVN/NIN) may have enrolled at once. */
    static final int MAX_DEVICES_PER_CUSTOMER = 5;

    private final DeviceRequests requests;
    private final AttestationVerifier attestation;
    private final IntegrityVerifier integrity;
    private final HoldAdapter partner;
    private final JdbcClient db;

    public EnrolmentService(DeviceRequests requests, AttestationVerifier attestation, IntegrityVerifier integrity,
            HoldAdapter partner, JdbcClient db) {
        this.requests = requests;
        this.attestation = attestation;
        this.integrity = integrity;
        this.partner = partner;
        this.db = db;
    }

    public byte[] enrol(byte[] body) {
        DeviceRequest r = requests.parseEnrolment(body);
        CborValue.Map p = r.payload();
        String token = new String(CborMaps.bytes(p, 0, 1, 512), StandardCharsets.UTF_8);
        List<byte[]> chain = CborMaps.bytesList(p, 1, 8, 8192);
        byte[] publicKey = CborMaps.bytes(p, 2, 65, 65);
        byte[] integrityToken = CborMaps.bytesOrNull(p, 3, 0, 16 * 1024);

        AttestationVerifier.AttestedKey key;
        try {
            key = attestation.verify(chain, publicKey, r.nonce(), AttestationPolicy.KeyKind.DEVICE);
        } catch (AttestationException e) {
            throw ApiException.forbidden("ATTESTATION_FAILED");
        }
        // Proof of possession: the request is signed by the key being enrolled.
        if (!r.envelope().isSignedBy(key.publicKey())) {
            throw ApiException.unauthorized("BAD_SIGNATURE");
        }
        requests.consumeNonce(r);
        IntegrityVerifier.Verdict verdict = integrity.verify(
                integrityToken == null ? new byte[0] : integrityToken, P256.sha256(r.envelope().body()));
        if (!verdict.passed()) {
            throw ApiException.forbidden("INTEGRITY_FAILED");
        }

        String partnerCustomerId;
        try {
            partnerCustomerId = partner.customerForToken(token);
        } catch (HoldAdapter.PartnerRefused e) {
            throw ApiException.forbidden("PARTNER_REFUSED");
        } catch (HoldAdapter.PartnerUnavailable e) {
            throw ApiException.unavailable("PARTNER_UNAVAILABLE");
        }

        byte[] customerRef = customerRefFor(partnerCustomerId);
        // Bound how many devices one customer can enrol: a stolen partner token can add an
        // attacker's (genuine) device, so cap the blast radius and make runaway enrolment visible.
        // Removing a device is a back-office action (not built yet); the cap is deliberately roomy.
        long devices = db.sql("SELECT count(*) FROM devices WHERE customer_ref = ?")
                .param(customerRef).query(Long.class).single();
        if (devices >= MAX_DEVICES_PER_CUSTOMER) {
            throw ApiException.forbidden("DEVICE_LIMIT");
        }
        byte[] deviceId = random(16);
        db.sql("INSERT INTO devices (device_id, customer_ref, public_key, tier, attestation_source, integrity_source)"
                        + " VALUES (?, ?, ?, ?, ?, ?)")
                .params(deviceId, customerRef, publicKey, key.tier().name(), key.source(), verdict.source())
                .update();
        return CborMaps.builder().bytes(0, deviceId).bytes(1, customerRef).encode();
    }

    /** The customer's pseudonymous reference; created once per partner customer. */
    private byte[] customerRefFor(String partnerCustomerId) {
        db.sql("INSERT INTO customers (customer_ref, partner_customer_id) VALUES (?, ?)"
                        + " ON CONFLICT (partner_customer_id) DO NOTHING")
                .params(random(16), partnerCustomerId)
                .update();
        return db.sql("SELECT customer_ref FROM customers WHERE partner_customer_id = ?")
                .param(partnerCustomerId).query(byte[].class).single();
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
