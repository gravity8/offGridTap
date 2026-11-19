package com.offgridtap.platform.api;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.Signed;
import java.security.InvalidKeyException;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Checks every phone request: well-formed, meant for this endpoint, signed by an enrolled
 * device's key, and carrying an unused, unexpired nonce. Only then is the payload trusted as
 * coming from that device.
 */
@Component
public class DeviceRequests {

    /** A request that passed; {@code bodyHash} is what the integrity token must be bound to. */
    public record Verified(DeviceRequest request, byte[] deviceId, byte[] customerRef, String tier, byte[] bodyHash) {
    }

    private final JdbcClient db;
    private final Nonces nonces;

    public DeviceRequests(JdbcClient db, Nonces nonces) {
        this.db = db;
        this.nonces = nonces;
    }

    /** For an enrolled device. */
    public Verified verify(byte[] body, long endpoint) {
        DeviceRequest r = parse(body, endpoint);
        Optional<Map<String, Object>> device = db.sql(
                        "SELECT public_key, customer_ref, tier FROM devices WHERE device_id = ?")
                .param(r.deviceId()).query().listOfRows().stream().findFirst();
        if (device.isEmpty()) {
            throw ApiException.unauthorized("UNKNOWN_DEVICE");
        }
        ECPublicKey key;
        try {
            key = P256.decodePublicKey((byte[]) device.get().get("public_key"));
        } catch (InvalidKeyException e) {
            throw new IllegalStateException("stored device key is invalid", e);
        }
        if (!r.envelope().isSignedBy(key)) {
            throw ApiException.unauthorized("BAD_SIGNATURE");
        }
        consumeNonce(r);
        return new Verified(r, r.deviceId(), (byte[]) device.get().get("customer_ref"),
                (String) device.get().get("tier"), P256.sha256(r.envelope().body()));
    }

    /**
     * For enrolment: the device isn't registered yet, so the caller checks the signature against
     * the key being attested, then calls {@link #consumeNonce}.
     */
    public DeviceRequest parseEnrolment(byte[] body) {
        DeviceRequest r = parse(body, DeviceRequest.ENROL);
        if (!Arrays.equals(r.deviceId(), DeviceRequest.NO_DEVICE)) {
            throw ApiException.badRequest("MALFORMED");
        }
        return r;
    }

    /**
     * For a merchant POS: the request is signed by the POS key from the merchant registry, not a
     * device key, so the caller checks the signature, then calls {@link #consumeNonce}.
     */
    public DeviceRequest parseMerchantSync(byte[] body) {
        return parse(body, DeviceRequest.MERCHANT_SYNC);
    }

    public void consumeNonce(DeviceRequest r) {
        if (!nonces.consume(r.nonce())) {
            throw ApiException.unauthorized("NONCE_INVALID");
        }
    }

    private static DeviceRequest parse(byte[] body, long endpoint) {
        DeviceRequest r;
        try {
            r = DeviceRequest.decode(Signed.decode(body));
        } catch (InvalidMessageException e) {
            throw ApiException.badRequest("MALFORMED");
        }
        if (r.endpoint() != endpoint) {
            throw ApiException.badRequest("WRONG_ENDPOINT");
        }
        return r;
    }
}
