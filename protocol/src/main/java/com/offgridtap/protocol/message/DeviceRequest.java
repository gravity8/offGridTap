package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.cbor.CborValue;

/**
 * An API request from a phone to the platform (message type 7), signed by the phone's attested
 * device key. The nonce comes from the platform, is good for one request only, and expires
 * quickly, so a captured request can't be replayed. The endpoint code is signed too, so a
 * request can't be redirected to another endpoint.
 *
 * <p>At enrolment the device has no ID yet: {@code device_id} is all zeros and the signature is
 * checked against the key being enrolled (proof of possession).
 */
public final class DeviceRequest {

    public static final long TYPE = 7;

    public static final long ENROL = 1;
    public static final long REQUEST_BATCH = 2;
    public static final long REFRESH_STAMP = 3;
    public static final long UPLOAD_LOG = 4;
    /** A merchant POS asks for its sync; {@code device_id} is the POS ID, signed by the POS key. */
    public static final long MERCHANT_SYNC = 5;

    public static final byte[] NO_DEVICE = new byte[16];

    private static final long DEVICE_ID = 2;
    private static final long NONCE = 3;
    private static final long ENDPOINT = 4;
    private static final long PAYLOAD = 5;

    private final Signed envelope;
    private final byte[] deviceId;
    private final byte[] nonce;
    private final long endpoint;
    private final CborValue.Map payload;

    private DeviceRequest(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.deviceId = f.bytes(DEVICE_ID, Fields.ID_LENGTH);
        this.nonce = f.bytes(NONCE, Fields.ID_LENGTH);
        this.endpoint = f.uint(ENDPOINT);
        byte[] p = f.bytes(PAYLOAD, 1, 64 * 1024);
        try {
            CborValue v = Cbor.decode(p);
            if (!(v instanceof CborValue.Map)) {
                throw new InvalidMessageException("device request: payload is not a map");
            }
            this.payload = (CborValue.Map) v;
        } catch (CborException e) {
            throw new InvalidMessageException("device request payload: " + e.getMessage(), e);
        }
    }

    public static DeviceRequest decode(Signed envelope) throws InvalidMessageException {
        return new DeviceRequest(envelope, Fields.read("device request", envelope.bodyMap(), TYPE,
                DEVICE_ID, NONCE, ENDPOINT, PAYLOAD));
    }

    /** Canonical body bytes, ready for the device key to sign. */
    public static byte[] body(byte[] deviceId, byte[] nonce, long endpoint, CborValue.Map payload) {
        Fields.requireLength("deviceId", deviceId, Fields.ID_LENGTH);
        Fields.requireLength("nonce", nonce, Fields.ID_LENGTH);
        return Cbor.encode(new Fields.Builder(TYPE)
                .bytes(DEVICE_ID, deviceId)
                .bytes(NONCE, nonce)
                .uint(ENDPOINT, endpoint)
                .bytes(PAYLOAD, Cbor.encode(payload))
                .build());
    }

    public Signed envelope() {
        return envelope;
    }

    public byte[] deviceId() {
        return Fields.copy(deviceId);
    }

    public byte[] nonce() {
        return Fields.copy(nonce);
    }

    public long endpoint() {
        return endpoint;
    }

    public CborValue.Map payload() {
        return payload;
    }
}
