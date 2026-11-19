package com.offgridtap.protocol.verify;

import static com.offgridtap.protocol.verify.Fixture.BATCH;
import static com.offgridtap.protocol.verify.Fixture.BATCH_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.CUSTOMER;
import static com.offgridtap.protocol.verify.Fixture.EARLIER_AMOUNT;
import static com.offgridtap.protocol.verify.Fixture.LIMIT;
import static com.offgridtap.protocol.verify.Fixture.MERCHANT;
import static com.offgridtap.protocol.verify.Fixture.MERCHANT_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.N;
import static com.offgridtap.protocol.verify.Fixture.NONCE;
import static com.offgridtap.protocol.verify.Fixture.NOW;
import static com.offgridtap.protocol.verify.Fixture.OTHER_MERCHANT;
import static com.offgridtap.protocol.verify.Fixture.OTHER_POS;
import static com.offgridtap.protocol.verify.Fixture.POS;
import static com.offgridtap.protocol.verify.Fixture.REQUEST_AMOUNT;
import static com.offgridtap.protocol.verify.Fixture.REQUEST_ID;
import static com.offgridtap.protocol.verify.Fixture.ROOT_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.STAMP_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.SYNC_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.SYNC_SEQ;
import static com.offgridtap.protocol.verify.Fixture.T0;
import static com.offgridtap.protocol.verify.Fixture.bundle;
import static com.offgridtap.protocol.verify.Fixture.id;
import static com.offgridtap.protocol.verify.Fixture.sign;
import static com.offgridtap.protocol.verify.VectorFiles.hex;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.message.MerchantSync;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.nfc.Apdu;
import com.offgridtap.protocol.nfc.Chunks;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/**
 * Writes the committed test vectors in {@code test-vectors/}. Run with
 * {@code gradle :protocol:generateVectors}. Keys are kept from the local, gitignored
 * private-keys.json when present, so bodies,
 * hashes of bodies and verdicts are stable; ECDSA signatures are randomized, so envelopes change
 * on every run. Regenerate only when the protocol changes.
 *
 * <p>Every verdict written is first computed by this library and checked against the expected
 * value, so a wrong expectation fails generation instead of becoming a wrong contract.
 */
public final class VectorGenerator {

    private final Fixture f;
    private final KeyPair device;
    private final KeyPair root;
    private final KeyPair syncIssuer;
    private final File dir;

    private VectorGenerator(Fixture f, KeyPair device, KeyPair root, KeyPair syncIssuer, File dir) {
        this.f = f;
        this.device = device;
        this.root = root;
        this.syncIssuer = syncIssuer;
        this.dir = dir;
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        // Private keys live only in a gitignored local file. Without it (fresh checkout), new keys
        // are generated and every vector changes.
        File privateFile = new File(dir, VectorFiles.PRIVATE_KEYS_FILE);
        List<KeyPair> keys;
        if (privateFile.exists()) {
            keys = VectorFiles.keyPairsFrom(VectorFiles.read(dir, VectorFiles.PRIVATE_KEYS_FILE),
                    VectorFiles.read(dir, VectorFiles.PUBLIC_KEYS_FILE));
        } else {
            keys = new ArrayList<>(Fixture.randomKeys());
            while (keys.size() < VectorFiles.KEY_NAMES.length) {
                keys.add(Fixture.newKeyPair());
            }
        }
        VectorFiles.write(dir, VectorFiles.PRIVATE_KEYS_FILE, VectorFiles.privateKeysJson(keys));
        VectorFiles.write(dir, VectorFiles.PUBLIC_KEYS_FILE, VectorFiles.publicKeysJson(keys));

        VectorGenerator g = new VectorGenerator(new Fixture(keys.subList(0, VectorFiles.FIXTURE_KEYS)),
                keys.get(VectorFiles.FIXTURE_KEYS), keys.get(VectorFiles.FIXTURE_KEYS + 1),
                keys.get(VectorFiles.FIXTURE_KEYS + 2), dir);
        g.cbor();
        g.messages();
        g.invalidMessages();
        g.merchantVerdicts();
        g.customerVerdicts();
        g.nfc();
        System.out.println("test vectors written to " + dir);
    }

    // ---- cbor.json ----

    private void cbor() throws Exception {
        JsonObject root = header("Deterministic CBOR subset. Valid: decode then encode gives identical bytes. "
                + "Invalid: must be rejected.");
        JsonArray valid = new JsonArray();
        for (String h : new String[] {"00", "17", "1818", "1903e8", "1a000f4240", "1b000000e8d4a51000",
                "1b7fffffffffffffff", "40", "4401020304", "80", "83010203", "a201020304",
                "a30001024401020304181882181940"}) {
            valid.add(h);
        }
        root.add("valid", valid);
        JsonArray invalid = new JsonArray();
        String[][] cases = {
            {"1817", "integer not in shortest form"},
            {"1900ff", "integer not in shortest form"},
            {"1a0000ffff", "integer not in shortest form"},
            {"1b00000000ffffffff", "integer not in shortest form"},
            {"580101", "length not in shortest form"},
            {"a203040102", "map keys out of order"},
            {"a201020102", "duplicate map key"},
            {"5f4101ff", "indefinite length"},
            {"9f01ff", "indefinite length"},
            {"bf0102ff", "indefinite length"},
            {"20", "negative integer"},
            {"6161", "text string"},
            {"f93c00", "float"},
            {"f5", "simple value"},
            {"c240", "tag"},
            {"a1410101", "byte-string map key"},
            {"1bffffffffffffffff", "integer above 2^63-1"},
            {"0000", "trailing bytes"},
            {"1903", "truncated"},
            {"5affffffff", "length beyond input"},
        };
        for (String[] c : cases) {
            JsonObject o = new JsonObject();
            o.addProperty("hex", c[0]);
            o.addProperty("why", c[1]);
            invalid.add(o);
        }
        root.add("invalid", invalid);
        // Self-check before writing.
        for (int i = 0; i < valid.size(); i++) {
            byte[] b = VectorFiles.unhex(valid.get(i).getAsString());
            if (!Arrays.equals(b, Cbor.encode(Cbor.decode(b)))) {
                throw new IllegalStateException("valid CBOR vector does not round-trip: " + valid.get(i));
            }
        }
        VectorFiles.write(dir, "cbor.json", root);
    }

    // ---- messages.json ----

    private void messages() throws Exception {
        JsonObject root = header("One valid instance of each message. Build the body from 'fields' and compare "
                + "with 'body'; decode 'envelope'; verify its signature with 'signer' from keys.json; "
                + "'hash' is SHA-256 of 'envelope'.");
        List<Signed> log = f.validLog(f.cert);
        Signed close = f.close(3, log.get(1).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT);
        Signed acceptance = f.acceptance(f.pos, log.get(1), 2);

        JsonObject cert = new JsonObject();
        cert.addProperty("batch_id", hex(BATCH));
        cert.addProperty("customer_ref", hex(CUSTOMER));
        cert.addProperty("model", "C");
        cert.addProperty("tier", "A");
        cert.addProperty("limit", LIMIT);
        JsonArray pubs = new JsonArray();
        for (int i = 1; i <= N; i++) {
            pubs.add("customer_" + i);
        }
        cert.add("keys", pubs);
        cert.addProperty("issued_at", T0);
        cert.addProperty("expires_at", T0 + 7 * 86_400);
        cert.addProperty("issuer_key_id", hex(BATCH_KEY_ID));
        cert.addProperty("hold_ref", hex("HOLD-1".getBytes(StandardCharsets.US_ASCII)));
        root.add("batch_certificate", message("batch_issuer", cert, f.cert));

        JsonObject stamp = new JsonObject();
        stamp.addProperty("batch_id", hex(BATCH));
        stamp.addProperty("stamped_at", NOW - 3600);
        stamp.addProperty("issuer_key_id", hex(STAMP_KEY_ID));
        root.add("freshness_stamp", message("stamp_issuer", stamp, f.stamp));

        JsonObject cred = new JsonObject();
        cred.addProperty("merchant_ref", hex(MERCHANT));
        cred.addProperty("pos_id", hex(POS));
        cred.addProperty("pos_key", "pos");
        cred.addProperty("display_name", hex("Mama Put".getBytes(StandardCharsets.UTF_8)));
        cred.addProperty("issued_at", T0);
        cred.addProperty("expires_at", T0 + MerchantCredential.MAX_LIFETIME_SECONDS);
        cred.addProperty("issuer_key_id", hex(MERCHANT_KEY_ID));
        root.add("merchant_credential", message("merchant_issuer", cred, f.credential));

        JsonObject req = new JsonObject();
        req.addProperty("merchant_ref", hex(MERCHANT));
        req.addProperty("pos_id", hex(POS));
        req.addProperty("request_id", hex(REQUEST_ID));
        req.addProperty("amount", REQUEST_AMOUNT);
        req.addProperty("currency", PaymentRequest.CURRENCY_NGN);
        req.addProperty("nonce", hex(NONCE));
        req.addProperty("created_at", NOW - 60);
        root.add("payment_request", message("pos", req, f.request));

        JsonObject pay = new JsonObject();
        pay.addProperty("batch_id", hex(BATCH));
        pay.addProperty("entry_no", 1);
        pay.addProperty("prev_hash", hex(f.cert.hash()));
        pay.addProperty("entry_type", "PAY");
        pay.addProperty("amount", EARLIER_AMOUNT);
        pay.addProperty("running_total", EARLIER_AMOUNT);
        pay.add("void_list", new JsonArray());
        pay.addProperty("time", NOW);
        pay.addProperty("merchant_ref", hex(OTHER_MERCHANT));
        pay.addProperty("pos_id", hex(OTHER_POS));
        pay.addProperty("request_id", hex(id(0x40)));
        pay.addProperty("nonce", hex(id(0x41)));
        root.add("log_entry_pay", message("customer_1", pay, log.get(0)));

        JsonObject cl = new JsonObject();
        cl.addProperty("batch_id", hex(BATCH));
        cl.addProperty("entry_no", 3);
        cl.addProperty("prev_hash", hex(log.get(1).hash()));
        cl.addProperty("entry_type", "CLOSE");
        cl.addProperty("amount", 0);
        cl.addProperty("running_total", EARLIER_AMOUNT + REQUEST_AMOUNT);
        cl.add("void_list", new JsonArray());
        cl.addProperty("time", NOW);
        root.add("log_entry_close", message("customer_3", cl, close));

        JsonObject acc = new JsonObject();
        acc.addProperty("entry_hash", hex(log.get(1).hash()));
        acc.addProperty("batch_id", hex(BATCH));
        acc.addProperty("entry_no", 2);
        acc.addProperty("merchant_ref", hex(MERCHANT));
        acc.addProperty("pos_id", hex(POS));
        acc.addProperty("accepted_at", NOW);
        acc.addProperty("sync_seq", SYNC_SEQ);
        root.add("acceptance_record", message("pos", acc, acceptance));

        // The trusted-key list, signed by the root key the phones ship with.
        Signed keyList = keyList(root(), 3);
        JsonObject kl = new JsonObject();
        kl.addProperty("list_version", 3);
        kl.addProperty("issued_at", T0);
        kl.add("keys", keyListJson());
        kl.addProperty("root_key_id", hex(ROOT_KEY_ID));
        root.add("key_list", message("root", kl, keyList));

        // A merchant sync answer, signed by the sync key, carrying that key list.
        byte[] syncNonce = id(0x72);
        List<byte[]> blockedCustomers = Arrays.asList(id(0x50));
        List<byte[]> blockedBatches = Arrays.asList(id(0x51), id(0x52));
        Signed sync = sign(syncIssuer, MerchantSync.body(MERCHANT, POS, syncNonce, SYNC_SEQ, NOW, 5_000_000,
                blockedCustomers, blockedBatches, keyList.encoded(), f.credential.encoded(), SYNC_KEY_ID));
        JsonObject ms = new JsonObject();
        ms.addProperty("merchant_ref", hex(MERCHANT));
        ms.addProperty("pos_id", hex(POS));
        ms.addProperty("nonce", hex(syncNonce));
        ms.addProperty("sync_seq", SYNC_SEQ);
        ms.addProperty("server_time", NOW);
        ms.addProperty("offline_limit", 5_000_000);
        ms.add("blocked_customers", hexArray(blockedCustomers));
        ms.add("blocked_batches", hexArray(blockedBatches));
        ms.addProperty("key_list", hex(keyList.encoded()));
        ms.addProperty("credential", hex(f.credential.encoded()));
        ms.addProperty("issuer_key_id", hex(SYNC_KEY_ID));
        root.add("merchant_sync", message("sync_issuer", ms, sync));

        // A stamp-refresh API request, signed by the phone's device key.
        byte[] deviceId = id(0x70);
        byte[] nonce = id(0x71);
        TreeMap<Long, CborValue> payload = new TreeMap<>();
        payload.put(0L, new CborValue.Bytes(BATCH));
        byte[] payloadBytes = Cbor.encode(new CborValue.Map(payload));
        Signed deviceRequest = sign(device, DeviceRequest.body(deviceId, nonce, DeviceRequest.REFRESH_STAMP,
                new CborValue.Map(payload)));
        JsonObject dr = new JsonObject();
        dr.addProperty("device_id", hex(deviceId));
        dr.addProperty("nonce", hex(nonce));
        dr.addProperty("endpoint", DeviceRequest.REFRESH_STAMP);
        dr.addProperty("payload", hex(payloadBytes));
        root.add("device_request", message("device", dr, deviceRequest));

        VectorFiles.write(dir, "messages.json", root);
    }

    private KeyPair root() {
        return root;
    }

    private List<KeyList.Entry> keyListEntries() {
        return Arrays.asList(
                new KeyList.Entry(BATCH_KEY_ID, P256.encodePublicKey(Fixture.pub(f.batchIssuer)),
                        TrustedKeys.Purpose.BATCH, false),
                new KeyList.Entry(STAMP_KEY_ID, P256.encodePublicKey(Fixture.pub(f.stampIssuer)),
                        TrustedKeys.Purpose.STAMP, false),
                new KeyList.Entry(MERCHANT_KEY_ID, P256.encodePublicKey(Fixture.pub(f.merchantIssuer)),
                        TrustedKeys.Purpose.MERCHANT, false),
                new KeyList.Entry(SYNC_KEY_ID, P256.encodePublicKey(Fixture.pub(syncIssuer)),
                        TrustedKeys.Purpose.SYNC, false));
    }

    private Signed keyList(KeyPair signer, long version) {
        return sign(signer, KeyList.body(version, T0, keyListEntries(), ROOT_KEY_ID));
    }

    private JsonArray keyListJson() {
        String[] names = {"batch_issuer", "stamp_issuer", "merchant_issuer", "sync_issuer"};
        JsonArray a = new JsonArray();
        List<KeyList.Entry> entries = keyListEntries();
        for (int i = 0; i < entries.size(); i++) {
            JsonObject k = new JsonObject();
            k.addProperty("key_id", hex(entries.get(i).keyId()));
            k.addProperty("key", names[i]);
            k.addProperty("purpose", entries.get(i).purpose().name());
            k.addProperty("revoked", entries.get(i).revoked());
            a.add(k);
        }
        return a;
    }

    private static JsonArray hexArray(List<byte[]> items) {
        JsonArray a = new JsonArray();
        for (byte[] b : items) {
            a.add(hex(b));
        }
        return a;
    }

    private static JsonObject message(String signer, JsonObject fields, Signed s) {
        JsonObject o = new JsonObject();
        o.addProperty("signer", signer);
        o.add("fields", fields);
        o.addProperty("body", hex(s.body()));
        o.addProperty("envelope", hex(s.encoded()));
        o.addProperty("hash", hex(s.hash()));
        return o;
    }

    // ---- invalid-messages.json ----

    private void invalidMessages() throws Exception {
        JsonObject root = header("Each envelope must be rejected when decoded as 'decode_as'. Bodies are signed "
                + "correctly by stamp_issuer, so only the stated defect is wrong.");
        long stampedAt = NOW - 3600;
        byte[] u0 = uint(0);
        byte[] type = uint(FreshnessStamp.TYPE);
        byte[] u1 = uint(1);
        byte[] batch = bstr(BATCH);
        byte[] at = uint(stampedAt);
        byte[] kid = bstr(STAMP_KEY_ID);

        JsonArray cases = new JsonArray();
        addInvalid(cases, "wrong_key_order", "map keys 2 and 3 swapped",
                signedStamp(map(5, u0, type, u1, u1, uint(3), at, uint(2), batch, uint(4), kid)));
        addInvalid(cases, "long_form_integer", "version 1 written as 0x18 0x01",
                signedStamp(map(5, u0, type, u1, new byte[] {0x18, 0x01}, uint(2), batch, uint(3), at, uint(4), kid)));
        addInvalid(cases, "indefinite_length_map", "body map has indefinite length",
                signedStamp(cat(new byte[] {(byte) 0xbf}, u0, type, u1, u1, uint(2), batch, uint(3), at, uint(4), kid,
                        new byte[] {(byte) 0xff})));
        addInvalid(cases, "extra_field", "field 5 is not defined for a freshness stamp",
                signedStamp(map(6, u0, type, u1, u1, uint(2), batch, uint(3), at, uint(4), kid, uint(5), u1)));
        addInvalid(cases, "missing_field", "stamped_at (3) missing",
                signedStamp(map(4, u0, type, u1, u1, uint(2), batch, uint(4), kid)));
        addInvalid(cases, "text_string", "batch_id as a text string",
                signedStamp(map(5, u0, type, u1, u1, uint(2), new byte[] {0x63, 'a', 'b', 'c'}, uint(3), at, uint(4), kid)));
        addInvalid(cases, "float", "stamped_at as a half-precision float",
                signedStamp(map(5, u0, type, u1, u1, uint(2), batch, uint(3), new byte[] {(byte) 0xf9, 0x3c, 0x00},
                        uint(4), kid)));
        addInvalid(cases, "unsupported_version", "version 2",
                signedStamp(map(5, u0, type, u1, uint(2), uint(2), batch, uint(3), at, uint(4), kid)));

        // Envelope-level defects on a valid body.
        byte[] body = FreshnessStamp.body(BATCH, stampedAt, STAMP_KEY_ID);
        byte[] raw = P256.sign(f.stampIssuer.getPrivate(), body);
        addInvalid(cases, "der_signature", "signature in DER, not raw r||s",
                envelope(body, derOf(raw)));
        addInvalid(cases, "high_s_signature", "valid ECDSA signature in high-S form (malleated twin)",
                envelope(body, highS(raw)));
        addInvalid(cases, "envelope_three_items", "envelope array has 3 items",
                Cbor.encode(new CborValue.Array(Arrays.<CborValue>asList(new CborValue.Bytes(body),
                        new CborValue.Bytes(raw), new CborValue.Uint(0)))));

        // A device request whose payload is not a CBOR map (an array instead).
        byte[] badPayload = Cbor.encode(new CborValue.Array(Arrays.<CborValue>asList(new CborValue.Uint(1))));
        byte[] drBody = cat(new byte[] {(byte) 0xa6}, u0, uint(DeviceRequest.TYPE), u1, u1, uint(2), bstr(id(0x70)),
                uint(3), bstr(id(0x71)), uint(4), uint(DeviceRequest.REFRESH_STAMP), uint(5), bstr(badPayload));
        JsonObject badDevice = new JsonObject();
        badDevice.addProperty("name", "device_request_payload_not_map");
        badDevice.addProperty("why", "device request payload is an array, not a map");
        badDevice.addProperty("decode_as", "device_request");
        badDevice.addProperty("envelope", hex(envelope(drBody, P256.sign(device.getPrivate(), drBody))));
        cases.add(badDevice);

        // Key lists and sync answers: the trust chain must hold, not just the encoding.
        addCase(cases, "key_list_not_signed_by_root", "a key list naming the root but signed by the stamp key",
                "key_list", keyList(f.stampIssuer, 3).encoded());
        byte[] otherRoot = {0x0e, 0, 0, 0, 0, 0, 0, 0x0e};
        addCase(cases, "key_list_other_root", "a key list naming another root key ID",
                "key_list", sign(this.root, KeyList.body(3, T0, keyListEntries(), otherRoot)).encoded());
        byte[] badPurpose = cat(new byte[] {(byte) 0xa6}, u0, uint(KeyList.TYPE), u1, u1, uint(2), uint(3), uint(3),
                uint(T0), uint(4), new byte[] {(byte) 0x81}, map(4, u0, bstr(BATCH_KEY_ID), u1,
                        bstr(P256.encodePublicKey(Fixture.pub(f.batchIssuer))), uint(2), uint(9), uint(3), u0),
                uint(5), bstr(ROOT_KEY_ID));
        addCase(cases, "key_list_unknown_purpose", "key purpose 9 is not defined",
                "key_list", envelope(badPurpose, P256.sign(this.root.getPrivate(), badPurpose)));
        byte[] syncBody = MerchantSync.body(MERCHANT, POS, id(0x72), SYNC_SEQ, NOW, 5_000_000,
                new ArrayList<byte[]>(), new ArrayList<byte[]>(), keyList(this.root, 3).encoded(), null, STAMP_KEY_ID);
        addCase(cases, "merchant_sync_wrong_purpose", "a sync answer signed by the stamp key (purpose STAMP)",
                "merchant_sync", envelope(syncBody, P256.sign(f.stampIssuer.getPrivate(), syncBody)));
        byte[] forgedList = MerchantSync.body(MERCHANT, POS, id(0x72), SYNC_SEQ, NOW, 5_000_000,
                new ArrayList<byte[]>(), new ArrayList<byte[]>(), keyList(f.stampIssuer, 3).encoded(), null,
                SYNC_KEY_ID);
        addCase(cases, "merchant_sync_forged_key_list", "a sync answer whose key list is not signed by the root",
                "merchant_sync", envelope(forgedList, P256.sign(syncIssuer.getPrivate(), forgedList)));

        JsonObject wrongType = new JsonObject();
        wrongType.addProperty("name", "wrong_message_type");
        wrongType.addProperty("why", "a valid freshness stamp decoded as a batch certificate");
        wrongType.addProperty("decode_as", "batch_certificate");
        wrongType.addProperty("envelope", hex(f.stamp.encoded()));
        cases.add(wrongType);

        root.add("cases", cases);
        VectorFiles.write(dir, "invalid-messages.json", root);
    }

    private static void addCase(JsonArray cases, String name, String why, String decodeAs, byte[] envelope) {
        JsonObject c = new JsonObject();
        c.addProperty("name", name);
        c.addProperty("why", why);
        c.addProperty("decode_as", decodeAs);
        c.addProperty("envelope", hex(envelope));
        cases.add(c);
    }

    private byte[] signedStamp(byte[] body) throws Exception {
        return envelope(body, P256.sign(f.stampIssuer.getPrivate(), body));
    }

    private static byte[] envelope(byte[] body, byte[] sig) {
        return Cbor.encode(new CborValue.Array(Arrays.<CborValue>asList(
                new CborValue.Bytes(body), new CborValue.Bytes(sig))));
    }

    private static void addInvalid(JsonArray cases, String name, String why, byte[] envelope) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("why", why);
        o.addProperty("decode_as", "freshness_stamp");
        o.addProperty("envelope", hex(envelope));
        cases.add(o);
    }

    // ---- merchant-verdicts.json ----

    private void merchantVerdicts() throws Exception {
        JsonObject root = header("Merchant decisions on tap-2 bundles. Build the context, run the merchant "
                + "checks on 'bundle', and expect 'expected'.");
        JsonArray cases = new JsonArray();
        List<Signed> log = f.validLog(f.cert);

        merchant(cases, "accept", "valid two-entry log paying the open request", f.validBundle(), f.ctx(), false,
                "ACCEPT", null);

        long rest = LIMIT - REQUEST_AMOUNT;
        Signed full1 = f.pay(1, f.cert.hash(), rest, rest, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        merchant(cases, "accept_total_at_limit", "running total exactly L",
                bundle(f.cert, f.stamp, Arrays.asList(full1, f.payForRequest(2, full1.hash(), LIMIT, new long[0]))),
                f.ctx(), false, "ACCEPT", null);

        merchant(cases, "accept_with_void", "entry 2 voids entry 1, totals unchanged",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0),
                        f.payForRequest(2, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {1}))),
                f.ctx(), false, "ACCEPT", null);

        Fixture.Ctx resend = f.ctx();
        resend.state = RequestState.accepted(f.decodedRequest(), log.get(1), f.acceptance(f.pos, log.get(1), 2));
        resend.acceptedSinceSync = resend.offlineLimit;
        resend.now = NOW + MerchantVerifier.STAMP_MAX_AGE_SECONDS;
        resend.lastSyncAt = resend.now - 60;
        merchant(cases, "resend_returns_stored_acceptance",
                "identical entry re-sent after accept: return stored acceptance even with full window and stale stamp",
                bundle(f.cert, f.stamp, log), resend, false, "RESEND", null);

        merchant(cases, "malformed", "not a bundle", new byte[] {1, 2, 3}, f.ctx(), false, "DECLINE", Reason.MALFORMED);

        Signed forged = f.certSignedBy(Fixture.newKeyPair(), BATCH_KEY_ID, BATCH);
        merchant(cases, "cert_unknown_signer", "certificate signed by a key nobody trusts",
                bundle(forged, f.stamp, f.validLog(forged)), f.ctx(), false, "DECLINE", Reason.CERT_SIGNATURE);
        Signed stampSigned = f.certSignedBy(f.stampIssuer, STAMP_KEY_ID, BATCH);
        merchant(cases, "cert_wrong_purpose", "certificate signed with the stamp key",
                bundle(stampSigned, f.stamp, f.validLog(stampSigned)), f.ctx(), false, "DECLINE", Reason.CERT_SIGNATURE);
        merchant(cases, "cert_revoked_key", "batch key revoked", f.validBundle(), f.ctx(), true, "DECLINE",
                Reason.CERT_SIGNATURE);

        Fixture.Ctx noTime = f.ctx();
        noTime.now = null;
        merchant(cases, "no_trusted_time", "merchant rebooted since sync", f.validBundle(), noTime, false, "DECLINE",
                Reason.NO_TRUSTED_TIME);
        Fixture.Ctx unsynced = f.ctx();
        unsynced.lastSyncAt = NOW - MerchantVerifier.SYNC_MAX_AGE_SECONDS - 1;
        merchant(cases, "merchant_not_synced", "last sync 12 h + 1 s ago", f.validBundle(), unsynced, false, "DECLINE",
                Reason.MERCHANT_NOT_SYNCED);
        Fixture.Ctx expired = f.ctx();
        expired.now = T0 + 7 * 86_400;
        expired.lastSyncAt = expired.now - 60;
        merchant(cases, "batch_expired", "now = expires_at", f.validBundle(), expired, false, "DECLINE",
                Reason.BATCH_EXPIRED);
        Signed otherStamp = sign(f.stampIssuer, FreshnessStamp.body(id(0x99), NOW - 3600, STAMP_KEY_ID));
        merchant(cases, "stamp_wrong_batch", "stamp for another batch",
                bundle(f.cert, otherStamp, log), f.ctx(), false, "DECLINE", Reason.STAMP_WRONG_BATCH);
        Signed batchKeyStamp = sign(f.batchIssuer, FreshnessStamp.body(BATCH, NOW - 3600, BATCH_KEY_ID));
        merchant(cases, "stamp_wrong_purpose", "stamp signed with the batch key",
                bundle(f.cert, batchKeyStamp, log), f.ctx(), false, "DECLINE", Reason.STAMP_SIGNATURE);
        Signed oldStamp = sign(f.stampIssuer, FreshnessStamp.body(BATCH, NOW - MerchantVerifier.STAMP_MAX_AGE_SECONDS - 1,
                STAMP_KEY_ID));
        merchant(cases, "stamp_stale", "stamp 48 h + 1 s old", bundle(f.cert, oldStamp, log), f.ctx(), false,
                "DECLINE", Reason.STAMP_STALE);

        Fixture.Ctx blocked = f.ctx();
        blocked.blocked = true;
        merchant(cases, "blocked", "customer or batch on block list", f.validBundle(), blocked, false, "DECLINE",
                Reason.BLOCKED);

        Signed gap = f.payForRequest(3, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0]);
        merchant(cases, "entry_gap", "entries 1 and 3", bundle(f.cert, f.stamp, Arrays.asList(log.get(0), gap)),
                f.ctx(), false, "DECLINE", Reason.ENTRY_NUMBERING);
        List<Signed> tooMany = new ArrayList<>(log);
        for (int i = 0; i < N; i++) {
            tooMany.add(log.get(0));
        }
        merchant(cases, "more_entries_than_keys", "n + 2 entries", bundle(f.cert, f.stamp, tooMany), f.ctx(), false,
                "DECLINE", Reason.ENTRY_NUMBERING);
        merchant(cases, "pay_uses_close_key", "a PAY at entry n", bundle(f.cert, f.stamp, payAtN()), f.ctx(), false,
                "DECLINE", Reason.PAY_USES_CLOSE_KEY);
        Signed otherBatch = f.payWithBatch(2, id(0x77), log.get(0).hash(), REQUEST_AMOUNT,
                EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0], MERCHANT, POS, REQUEST_ID, NONCE);
        merchant(cases, "entry_other_batch", "entry 2 names another batch",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0), otherBatch)), f.ctx(), false, "DECLINE",
                Reason.ENTRY_BATCH_MISMATCH);
        Signed wrongKey = sign(f.customerKeys.get(2), log.get(1).body());
        merchant(cases, "entry_wrong_key", "entry 2 signed by key 3",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0), wrongKey)), f.ctx(), false, "DECLINE",
                Reason.ENTRY_SIGNATURE);
        Signed badLink = f.payForRequest(2, new byte[32], EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0]);
        merchant(cases, "hash_link_broken", "entry 2 prev_hash is zeros",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0), badLink)), f.ctx(), false, "DECLINE",
                Reason.HASH_LINK);
        Signed unlinked = f.payForRequest(1, new byte[32], REQUEST_AMOUNT, new long[0]);
        merchant(cases, "first_entry_unlinked", "entry 1 not linked to the certificate (hidden history)",
                bundle(f.cert, f.stamp, Arrays.asList(unlinked)), f.ctx(), false, "DECLINE", Reason.HASH_LINK);
        Signed close1 = f.close(1, f.cert.hash(), 0);
        merchant(cases, "entry_after_close", "PAY after CLOSE",
                bundle(f.cert, f.stamp, Arrays.asList(close1, f.payForRequest(2, close1.hash(), REQUEST_AMOUNT,
                        new long[0]))), f.ctx(), false, "DECLINE", Reason.ENTRY_AFTER_CLOSE);
        Signed zero = f.pay(1, f.cert.hash(), 0, 0, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        merchant(cases, "zero_amount_pay", "PAY of 0",
                bundle(f.cert, f.stamp, Arrays.asList(zero, f.payForRequest(2, zero.hash(), REQUEST_AMOUNT,
                        new long[0]))), f.ctx(), false, "DECLINE", Reason.AMOUNT_INVALID);
        Signed badTotal = f.payForRequest(2, log.get(0).hash(), REQUEST_AMOUNT, new long[0]);
        merchant(cases, "running_total_wrong", "entry 2 total ignores entry 1",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0), badTotal)), f.ctx(), false, "DECLINE",
                Reason.RUNNING_TOTAL_MISMATCH);
        long big = LIMIT - REQUEST_AMOUNT + 1;
        Signed bigPay = f.pay(1, f.cert.hash(), big, big, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        merchant(cases, "over_limit", "running total L + 1",
                bundle(f.cert, f.stamp, Arrays.asList(bigPay, f.payForRequest(2, bigPay.hash(), big + REQUEST_AMOUNT,
                        new long[0]))), f.ctx(), false, "DECLINE", Reason.OVER_LIMIT);
        merchant(cases, "void_names_itself", "entry 2 voids entry 2",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0), f.payForRequest(2, log.get(0).hash(),
                        EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {2}))), f.ctx(), false, "DECLINE",
                Reason.VOID_LIST_INVALID);
        merchant(cases, "void_duplicate", "void list [1, 1]",
                bundle(f.cert, f.stamp, Arrays.asList(log.get(0), f.payForRequest(2, log.get(0).hash(),
                        EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {1, 1}))), f.ctx(), false, "DECLINE",
                Reason.VOID_LIST_INVALID);
        merchant(cases, "close_is_not_a_payment", "last entry is CLOSE",
                bundle(f.cert, f.stamp, Arrays.asList(close1)), f.ctx(), false, "DECLINE", Reason.NOT_A_PAYMENT);
        Fixture.Ctx noRequest = f.ctx();
        noRequest.state = null;
        merchant(cases, "request_not_open", "no such open request", f.validBundle(), noRequest, false, "DECLINE",
                Reason.REQUEST_NOT_OPEN);
        merchant(cases, "amount_differs", "entry signs 900000 for a 400000 request",
                bundle(f.cert, f.stamp, Arrays.asList(f.pay(1, f.cert.hash(), 900_000, 900_000, new long[0], MERCHANT,
                        POS, REQUEST_ID, NONCE))), f.ctx(), false, "DECLINE", Reason.REQUEST_MISMATCH);
        merchant(cases, "other_merchant", "entry names another merchant",
                bundle(f.cert, f.stamp, Arrays.asList(f.pay(1, f.cert.hash(), REQUEST_AMOUNT, REQUEST_AMOUNT,
                        new long[0], OTHER_MERCHANT, POS, REQUEST_ID, NONCE))), f.ctx(), false, "DECLINE",
                Reason.REQUEST_MISMATCH);
        merchant(cases, "wrong_nonce", "entry carries another nonce",
                bundle(f.cert, f.stamp, Arrays.asList(f.pay(1, f.cert.hash(), REQUEST_AMOUNT, REQUEST_AMOUNT,
                        new long[0], MERCHANT, POS, REQUEST_ID, id(0x55)))), f.ctx(), false, "DECLINE",
                Reason.REQUEST_MISMATCH);
        Fixture.Ctx used = f.ctx();
        Signed earlier = f.payForRequest(1, f.cert.hash(), REQUEST_AMOUNT, new long[0]);
        used.state = RequestState.accepted(f.decodedRequest(), earlier, f.acceptance(f.pos, earlier, 1));
        merchant(cases, "request_already_used", "a different entry for an already accepted request",
                f.validBundle(), used, false, "DECLINE", Reason.REQUEST_ALREADY_USED);
        Fixture.Ctx full = f.ctx();
        full.acceptedSinceSync = full.offlineLimit - REQUEST_AMOUNT + 1;
        merchant(cases, "merchant_limit", "window total would exceed the merchant's offline limit",
                f.validBundle(), full, false, "DECLINE", Reason.MERCHANT_LIMIT);

        root.add("cases", cases);
        VectorFiles.write(dir, "merchant-verdicts.json", root);
    }

    private List<Signed> payAtN() {
        List<Signed> out = new ArrayList<>();
        byte[] prev = f.cert.hash();
        long total = 0;
        for (int no = 1; no < N; no++) {
            total += 1_000;
            Signed e = f.pay(no, prev, 1_000, total, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x50 + no), id(0x60 + no));
            out.add(e);
            prev = e.hash();
        }
        out.add(f.payForRequest(N, prev, total + REQUEST_AMOUNT, new long[0]));
        return out;
    }

    private void merchant(JsonArray cases, String name, String why, byte[] bundleBytes, Fixture.Ctx ctx,
            boolean batchKeyRevoked, String verdict, Reason reason) throws Exception {
        JsonObject context = VectorFiles.merchantContextJson(f, ctx, VectorFiles.trustedKeysJson(f, batchKeyRevoked));
        Result<MerchantVerifier.Decision> actual = MerchantVerifier.verify(bundleBytes,
                VectorFiles.merchantContextFrom(context));
        String actualVerdict = !actual.isOk() ? "DECLINE" : actual.value().isResend() ? "RESEND" : "ACCEPT";
        if (!actualVerdict.equals(verdict) || actual.reason() != reason) {
            throw new IllegalStateException(name + ": expected " + verdict + " " + reason + ", got " + actual);
        }
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("why", why);
        o.addProperty("bundle", hex(bundleBytes));
        o.add("context", context);
        JsonObject exp = new JsonObject();
        exp.addProperty("verdict", verdict);
        if (reason != null) {
            exp.addProperty("reason", reason.name());
        }
        o.add("expected", exp);
        cases.add(o);
    }

    // ---- customer-verdicts.json ----

    private void customerVerdicts() throws Exception {
        JsonObject root = header("Customer checks. tap1: verify a payment-request message. acceptance: verify an "
                + "acceptance record against the tap-1 credential and the customer's own entry j.");
        JsonArray tap1 = new JsonArray();
        tap1(tap1, "ok", f.credential, f.request, NOW, LIMIT, 1, null);
        tap1(tap1, "credential_unknown_signer", sign(Fixture.newKeyPair(), f.credential.body()), f.request, NOW,
                LIMIT, 1, Reason.CREDENTIAL_SIGNATURE);
        tap1(tap1, "credential_expired", f.credential, f.request, T0 + MerchantCredential.MAX_LIFETIME_SECONDS,
                LIMIT, 1, Reason.CREDENTIAL_EXPIRED);
        tap1(tap1, "no_trusted_time", f.credential, f.request, null, LIMIT, 1, Reason.NO_TRUSTED_TIME);
        tap1(tap1, "request_not_signed_by_pos", f.credential, sign(Fixture.newKeyPair(), f.request.body()), NOW,
                LIMIT, 1, Reason.REQUEST_SIGNATURE);
        tap1(tap1, "request_for_other_pos", f.credential,
                sign(f.pos, PaymentRequest.body(MERCHANT, OTHER_POS, REQUEST_ID, REQUEST_AMOUNT, NONCE, NOW)), NOW,
                LIMIT, 1, Reason.REQUEST_MISMATCH);
        tap1(tap1, "insufficient_room", f.credential, f.request, NOW, REQUEST_AMOUNT - 1, 1, Reason.INSUFFICIENT_ROOM);
        tap1(tap1, "only_close_key_left", f.credential, f.request, NOW, LIMIT, N, Reason.NO_PAY_KEY_LEFT);
        root.add("tap1", tap1);

        List<Signed> log = f.validLog(f.cert);
        JsonArray acc = new JsonArray();
        acceptance(acc, "ok", f.acceptance(f.pos, log.get(1), 2), log.get(1), null);
        acceptance(acc, "not_signed_by_pos", f.acceptance(Fixture.newKeyPair(), log.get(1), 2), log.get(1),
                Reason.ACCEPTANCE_SIGNATURE);
        acceptance(acc, "covers_other_entry", f.acceptance(f.pos, log.get(0), 2), log.get(1),
                Reason.ACCEPTANCE_MISMATCH);
        acceptance(acc, "wrong_entry_no", f.acceptance(f.pos, log.get(1), 3), log.get(1), Reason.ACCEPTANCE_MISMATCH);
        root.add("acceptance", acc);
        VectorFiles.write(dir, "customer-verdicts.json", root);
    }

    private void tap1(JsonArray cases, String name, Signed credential, Signed request, Long now, long room,
            long nextEntryNo, Reason reason) throws Exception {
        byte[] msg = PaymentBundle.encodeRequest(credential, request);
        Result<?> actual = CustomerVerifier.verifyRequest(msg, f.trusted, now, room, nextEntryNo, N);
        if (actual.reason() != reason) {
            throw new IllegalStateException("tap1 " + name + ": expected " + reason + ", got " + actual);
        }
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("message", hex(msg));
        o.add("trusted_keys", VectorFiles.trustedKeysJson(f, false));
        o.addProperty("now", now);
        o.addProperty("room", room);
        o.addProperty("next_entry_no", nextEntryNo);
        o.addProperty("key_count", N);
        o.addProperty("expected", reason == null ? "OK" : reason.name());
        cases.add(o);
    }

    private void acceptance(JsonArray cases, String name, Signed acceptance, Signed ownEntry, Reason reason)
            throws Exception {
        Result<?> actual = CustomerVerifier.verifyAcceptance(acceptance.encoded(),
                MerchantCredential.decode(f.credential), ownEntry);
        if (actual.reason() != reason) {
            throw new IllegalStateException("acceptance " + name + ": expected " + reason + ", got " + actual);
        }
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("acceptance", hex(acceptance.encoded()));
        o.addProperty("credential", hex(f.credential.encoded()));
        o.addProperty("own_entry", hex(ownEntry.encoded()));
        o.addProperty("expected", reason == null ? "OK" : reason.name());
        cases.add(o);
    }

    // ---- nfc.json ----

    private void nfc() {
        JsonObject root = header("NFC transport bytes. Commands must match exactly; 'chunks' is 'message' split "
                + "at 'chunk_size'.");
        root.addProperty("aid", hex(Apdu.AID));
        root.addProperty("select", hex(Apdu.select()));
        root.addProperty("get_bundle_chunk_0", hex(Apdu.get(Apdu.KIND_BUNDLE, 0)));
        root.addProperty("put_acceptance_chunk_1_last", hex(Apdu.put(Apdu.KIND_ACCEPTANCE, 1, true, new byte[] {1, 2, 3})));
        root.addProperty("response_ok", hex(Apdu.response(Apdu.SW_OK)));
        byte[] message = f.validBundle();
        root.addProperty("message", hex(message));
        root.addProperty("chunk_size", Chunks.DEFAULT_CHUNK_SIZE);
        JsonArray chunks = new JsonArray();
        List<byte[]> parts = Chunks.split(message, Chunks.DEFAULT_CHUNK_SIZE);
        for (byte[] c : parts) {
            chunks.add(hex(c));
        }
        root.add("chunks", chunks);
        JsonArray answers = new JsonArray();
        for (int i = 0; i < parts.size(); i++) {
            answers.add(hex(Apdu.response(Chunks.getAnswer(parts.get(i), i == parts.size() - 1), Apdu.SW_OK)));
        }
        root.add("get_answers", answers);
        try {
            VectorFiles.write(dir, "nfc.json", root);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- raw CBOR building for deliberately broken bodies ----

    private static byte[] uint(long v) {
        return Cbor.encode(new CborValue.Uint(v));
    }

    private static byte[] bstr(byte[] b) {
        return Cbor.encode(new CborValue.Bytes(b));
    }

    /** Map header for {@code count} pairs followed by key/value bytes exactly as given. */
    private static byte[] map(int count, byte[]... parts) {
        byte[][] all = new byte[parts.length + 1][];
        all[0] = new byte[] {(byte) (0xa0 | count)};
        System.arraycopy(parts, 0, all, 1, parts.length);
        return cat(all);
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    private static byte[] derOf(byte[] raw) {
        byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)).toByteArray();
        return cat(new byte[] {0x30, (byte) (4 + r.length + s.length), 0x02, (byte) r.length}, r,
                new byte[] {0x02, (byte) s.length}, s);
    }

    private static byte[] highS(byte[] raw) {
        BigInteger n = new BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);
        BigInteger s = n.subtract(new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)));
        byte[] b = s.toByteArray();
        byte[] out = raw.clone();
        Arrays.fill(out, 32, 64, (byte) 0);
        int start = Math.max(0, b.length - 32);
        System.arraycopy(b, start, out, 64 - (b.length - start), b.length - start);
        return out;
    }

    private static JsonObject header(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("protocol_version", 1);
        o.addProperty("description", description);
        return o;
    }
}
