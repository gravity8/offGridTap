package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.List;

/**
 * A signed envelope {@code [body: bstr, sig: bstr(64)]}, kept exactly as received.
 *
 * <p>Hashing and verification always use the received bytes, never a re-encoding. Decoding
 * rejects non-canonical CBOR and non-canonical (high-S or out-of-range) signatures, so each
 * body has exactly one valid envelope.
 */
public final class Signed {

    private final byte[] encoded;
    private final byte[] body;
    private final byte[] signature;

    private Signed(byte[] encoded, byte[] body, byte[] signature) {
        this.encoded = encoded;
        this.body = body;
        this.signature = signature;
    }

    /** Parses received envelope bytes. */
    public static Signed decode(byte[] encoded) throws InvalidMessageException {
        byte[] copy = encoded.clone();
        CborValue value;
        try {
            value = Cbor.decode(copy);
        } catch (CborException e) {
            throw new InvalidMessageException("envelope: " + e.getMessage(), e);
        }
        if (!(value instanceof CborValue.Array)) {
            throw new InvalidMessageException("envelope is not an array");
        }
        List<CborValue> items = ((CborValue.Array) value).items();
        if (items.size() != 2
                || !(items.get(0) instanceof CborValue.Bytes)
                || !(items.get(1) instanceof CborValue.Bytes)) {
            throw new InvalidMessageException("envelope must be [body: bstr, sig: bstr]");
        }
        byte[] body = ((CborValue.Bytes) items.get(0)).value();
        byte[] sig = ((CborValue.Bytes) items.get(1)).value();
        if (!P256.isCanonical(sig)) {
            throw new InvalidMessageException("signature is not canonical (64 bytes, low-S, in range)");
        }
        return new Signed(copy, body, sig);
    }

    /** Builds an envelope for a body this side just signed. */
    public static Signed of(byte[] body, byte[] signature) throws InvalidMessageException {
        byte[] encoded = Cbor.encode(new CborValue.Array(Arrays.<CborValue>asList(
                new CborValue.Bytes(body), new CborValue.Bytes(signature))));
        return decode(encoded);
    }

    /** The envelope bytes exactly as received; this is what gets stored and hashed. */
    public byte[] encoded() {
        return encoded.clone();
    }

    /** The signed body bytes exactly as received. */
    public byte[] body() {
        return body.clone();
    }

    public byte[] signature() {
        return signature.clone();
    }

    /** SHA-256 of the envelope bytes as received. */
    public byte[] hash() {
        return P256.sha256(encoded);
    }

    /** True if {@code key} signed exactly this body. */
    public boolean isSignedBy(ECPublicKey key) {
        return P256.verify(key, body, signature);
    }

    /** Strictly decodes the body as a CBOR map. */
    public CborValue.Map bodyMap() throws InvalidMessageException {
        CborValue value;
        try {
            value = Cbor.decode(body);
        } catch (CborException e) {
            throw new InvalidMessageException("body: " + e.getMessage(), e);
        }
        if (!(value instanceof CborValue.Map)) {
            throw new InvalidMessageException("body is not a map");
        }
        return (CborValue.Map) value;
    }

    /** Two envelopes are the same entry when their bodies are identical. */
    public boolean sameBodyAs(Signed other) {
        return Arrays.equals(body, other.body);
    }
}
