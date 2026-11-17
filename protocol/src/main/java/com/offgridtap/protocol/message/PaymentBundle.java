package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.cbor.CborValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The two NFC payloads. Nested envelopes travel as byte strings so the receiver stores and
 * hashes each one's exact bytes, never a re-encoding.
 *
 * <ul>
 *   <li>Tap 1, merchant to customer: {@code [credential, request]}</li>
 *   <li>Tap 2, customer to merchant: {@code [certificate, stamp, [entry 1 .. entry j]]}</li>
 * </ul>
 */
public final class PaymentBundle {

    private final Signed certificate;
    private final Signed stamp;
    private final List<Signed> entries;

    private PaymentBundle(Signed certificate, Signed stamp, List<Signed> entries) {
        this.certificate = certificate;
        this.stamp = stamp;
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
    }

    public static byte[] encode(Signed certificate, Signed stamp, List<Signed> entries) {
        List<CborValue> es = new ArrayList<>();
        for (Signed e : entries) {
            es.add(new CborValue.Bytes(e.encoded()));
        }
        return Cbor.encode(new CborValue.Array(Arrays.asList(
                new CborValue.Bytes(certificate.encoded()),
                new CborValue.Bytes(stamp.encoded()),
                new CborValue.Array(es))));
    }

    public static PaymentBundle decode(byte[] encoded) throws InvalidMessageException {
        List<CborValue> top = array(decodeCbor(encoded), 3, "bundle");
        List<CborValue> rawEntries = array(top.get(2), -1, "bundle entries");
        if (rawEntries.isEmpty()) {
            throw new InvalidMessageException("bundle: no entries");
        }
        List<Signed> entries = new ArrayList<>();
        for (CborValue e : rawEntries) {
            entries.add(envelope(e));
        }
        return new PaymentBundle(envelope(top.get(0)), envelope(top.get(1)), entries);
    }

    /** Tap 1 payload. */
    public static byte[] encodeRequest(Signed credential, Signed request) {
        return Cbor.encode(new CborValue.Array(Arrays.<CborValue>asList(
                new CborValue.Bytes(credential.encoded()),
                new CborValue.Bytes(request.encoded()))));
    }

    /** Tap 1 payload: returns {@code [credential, request]}. */
    public static Signed[] decodeRequest(byte[] encoded) throws InvalidMessageException {
        List<CborValue> top = array(decodeCbor(encoded), 2, "request message");
        return new Signed[] {envelope(top.get(0)), envelope(top.get(1))};
    }

    public Signed certificate() {
        return certificate;
    }

    public Signed stamp() {
        return stamp;
    }

    /** Entries 1..j in the order received. */
    public List<Signed> entries() {
        return entries;
    }

    private static CborValue decodeCbor(byte[] encoded) throws InvalidMessageException {
        try {
            return Cbor.decode(encoded);
        } catch (CborException e) {
            throw new InvalidMessageException("bundle: " + e.getMessage(), e);
        }
    }

    private static List<CborValue> array(CborValue v, int size, String what) throws InvalidMessageException {
        if (!(v instanceof CborValue.Array)) {
            throw new InvalidMessageException(what + " is not an array");
        }
        List<CborValue> items = ((CborValue.Array) v).items();
        if (size >= 0 && items.size() != size) {
            throw new InvalidMessageException(what + " must have " + size + " items");
        }
        return items;
    }

    private static Signed envelope(CborValue v) throws InvalidMessageException {
        if (!(v instanceof CborValue.Bytes)) {
            throw new InvalidMessageException("bundle: envelope must be carried as a byte string");
        }
        return Signed.decode(((CborValue.Bytes) v).value());
    }
}
