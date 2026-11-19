package com.offgridtap.protocol.verify;

import static com.offgridtap.protocol.verify.VectorFiles.bytes;
import static com.offgridtap.protocol.verify.VectorFiles.unhex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.message.MerchantSync;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.nfc.Apdu;
import com.offgridtap.protocol.nfc.Chunks;
import java.io.File;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Replays the committed test vectors against this implementation. The Kotlin SDKs must pass the
 * same files; if this test fails, either the code drifted from the contract or the vectors need
 * regenerating because the protocol changed on purpose.
 */
class VectorsTest {

    private static File dir;
    private static Map<String, ECPublicKey> keys;

    @BeforeAll
    static void load() throws Exception {
        dir = VectorFiles.dir();
        // Public keys only: verifying the vectors never needs a private key.
        keys = VectorFiles.publicKeysFrom(VectorFiles.read(dir, VectorFiles.PUBLIC_KEYS_FILE));
    }

    private static ECPublicKey pub(String name) {
        return keys.get(name);
    }

    // The committed vectors must never carry private key material again.
    @Test
    void noPrivateKeyMaterialInCommittedVectors() throws Exception {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json")
                && !name.equals(VectorFiles.PRIVATE_KEYS_FILE));
        assertTrue(files != null && files.length > 0);
        for (File f : files) {
            String text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(!text.contains("private"), f.getName() + " mentions private key material");
        }
    }

    @Test
    void cbor() throws Exception {
        JsonObject v = VectorFiles.read(dir, "cbor.json");
        for (JsonElement e : v.getAsJsonArray("valid")) {
            byte[] b = unhex(e.getAsString());
            assertArrayEquals(b, Cbor.encode(Cbor.decode(b)), e.getAsString());
        }
        for (JsonElement e : v.getAsJsonArray("invalid")) {
            JsonObject c = e.getAsJsonObject();
            assertThrows(CborException.class, () -> Cbor.decode(bytes(c, "hex")), c.get("why").getAsString());
        }
    }

    // Building each body from its fields must give exactly the committed bytes: this is what
    // proves another implementation encodes identically.
    @Test
    void messagesEncodeVerifyAndHashExactly() throws Exception {
        JsonObject v = VectorFiles.read(dir, "messages.json");
        for (Map.Entry<String, JsonElement> m : v.entrySet()) {
            if (!m.getValue().isJsonObject()) {
                continue;
            }
            JsonObject o = m.getValue().getAsJsonObject();
            Signed s = Signed.decode(bytes(o, "envelope"));
            assertArrayEquals(bytes(o, "body"), s.body(), m.getKey());
            assertArrayEquals(bytes(o, "hash"), s.hash(), m.getKey());
            assertTrue(s.isSignedBy(pub(o.get("signer").getAsString())), m.getKey());
            assertArrayEquals(bytes(o, "body"), build(m.getKey(), o.getAsJsonObject("fields")), m.getKey());
            decodeAs(m.getKey(), s);
        }
    }

    @Test
    void invalidMessagesAreRejected() throws Exception {
        JsonObject v = VectorFiles.read(dir, "invalid-messages.json");
        for (JsonElement e : v.getAsJsonArray("cases")) {
            JsonObject c = e.getAsJsonObject();
            String as = c.get("decode_as").getAsString();
            assertThrows(InvalidMessageException.class,
                    () -> decodeAs(as, Signed.decode(bytes(c, "envelope"))), c.get("name").getAsString());
        }
    }

    @Test
    void merchantVerdicts() throws Exception {
        JsonObject v = VectorFiles.read(dir, "merchant-verdicts.json");
        int count = 0;
        for (JsonElement e : v.getAsJsonArray("cases")) {
            JsonObject c = e.getAsJsonObject();
            Result<MerchantVerifier.Decision> r = MerchantVerifier.verify(bytes(c, "bundle"),
                    VectorFiles.merchantContextFrom(c.getAsJsonObject("context")));
            JsonObject exp = c.getAsJsonObject("expected");
            String verdict = !r.isOk() ? "DECLINE" : r.value().isResend() ? "RESEND" : "ACCEPT";
            String name = c.get("name").getAsString();
            assertEquals(exp.get("verdict").getAsString(), verdict, name);
            if (exp.has("reason")) {
                assertEquals(exp.get("reason").getAsString(), r.reason().name(), name);
            }
            count++;
        }
        assertTrue(count >= 30, "expected every merchant case, found " + count);
    }

    @Test
    void customerVerdicts() throws Exception {
        JsonObject v = VectorFiles.read(dir, "customer-verdicts.json");
        for (JsonElement e : v.getAsJsonArray("tap1")) {
            JsonObject c = e.getAsJsonObject();
            Long now = c.get("now").isJsonNull() ? null : c.get("now").getAsLong();
            Result<?> r = CustomerVerifier.verifyRequest(bytes(c, "message"),
                    VectorFiles.trustedKeysFrom(c.getAsJsonArray("trusted_keys")), now, c.get("room").getAsLong(),
                    c.get("next_entry_no").getAsLong(), c.get("key_count").getAsInt());
            assertEquals(c.get("expected").getAsString(), r.isOk() ? "OK" : r.reason().name(),
                    c.get("name").getAsString());
        }
        for (JsonElement e : v.getAsJsonArray("acceptance")) {
            JsonObject c = e.getAsJsonObject();
            Result<?> r = CustomerVerifier.verifyAcceptance(bytes(c, "acceptance"),
                    MerchantCredential.decode(Signed.decode(bytes(c, "credential"))),
                    Signed.decode(bytes(c, "own_entry")));
            assertEquals(c.get("expected").getAsString(), r.isOk() ? "OK" : r.reason().name(),
                    c.get("name").getAsString());
        }
    }

    @Test
    void nfcBytes() throws Exception {
        JsonObject v = VectorFiles.read(dir, "nfc.json");
        assertArrayEquals(bytes(v, "aid"), Apdu.AID);
        assertArrayEquals(bytes(v, "select"), Apdu.select());
        assertArrayEquals(bytes(v, "get_bundle_chunk_0"), Apdu.get(Apdu.KIND_BUNDLE, 0));
        assertArrayEquals(bytes(v, "put_acceptance_chunk_1_last"),
                Apdu.put(Apdu.KIND_ACCEPTANCE, 1, true, new byte[] {1, 2, 3}));
        assertArrayEquals(bytes(v, "response_ok"), Apdu.response(Apdu.SW_OK));

        byte[] message = bytes(v, "message");
        List<byte[]> chunks = Chunks.split(message, v.get("chunk_size").getAsInt());
        JsonArray expected = v.getAsJsonArray("chunks");
        assertEquals(expected.size(), chunks.size());
        JsonArray answers = v.getAsJsonArray("get_answers");
        Chunks.Reassembler r = new Chunks.Reassembler();
        for (int i = 0; i < chunks.size(); i++) {
            assertArrayEquals(unhex(expected.get(i).getAsString()), chunks.get(i));
            byte[] data = Apdu.responseData(unhex(answers.get(i).getAsString()));
            byte[] chunk = new byte[data.length - 1];
            System.arraycopy(data, 1, chunk, 0, chunk.length);
            r.offer(i, (data[0] & 1) != 0, chunk);
        }
        assertArrayEquals(message, r.message());
    }

    // ---- building bodies from vector fields ----

    private static byte[] build(String type, JsonObject f) {
        switch (type) {
            case "batch_certificate": {
                List<ECPublicKey> pks = new ArrayList<>();
                for (JsonElement k : f.getAsJsonArray("keys")) {
                    pks.add(pub(k.getAsString()));
                }
                assertEquals("C", f.get("model").getAsString());
                return BatchCertificate.modelCBody(bytes(f, "batch_id"), bytes(f, "customer_ref"),
                        BatchCertificate.Tier.valueOf(f.get("tier").getAsString()), f.get("limit").getAsLong(), pks,
                        f.get("issued_at").getAsLong(), f.get("expires_at").getAsLong(), bytes(f, "issuer_key_id"),
                        bytes(f, "hold_ref"));
            }
            case "freshness_stamp":
                return FreshnessStamp.body(bytes(f, "batch_id"), f.get("stamped_at").getAsLong(),
                        bytes(f, "issuer_key_id"));
            case "merchant_credential":
                return MerchantCredential.body(bytes(f, "merchant_ref"), bytes(f, "pos_id"),
                        pub(f.get("pos_key").getAsString()), bytes(f, "display_name"), f.get("issued_at").getAsLong(),
                        f.get("expires_at").getAsLong(), bytes(f, "issuer_key_id"));
            case "payment_request":
                assertEquals(PaymentRequest.CURRENCY_NGN, f.get("currency").getAsLong());
                return PaymentRequest.body(bytes(f, "merchant_ref"), bytes(f, "pos_id"), bytes(f, "request_id"),
                        f.get("amount").getAsLong(), bytes(f, "nonce"), f.get("created_at").getAsLong());
            case "log_entry_pay":
                return LogEntry.payBody(bytes(f, "batch_id"), f.get("entry_no").getAsLong(), bytes(f, "prev_hash"),
                        f.get("amount").getAsLong(), f.get("running_total").getAsLong(), longs(f, "void_list"),
                        f.get("time").getAsLong(), bytes(f, "merchant_ref"), bytes(f, "pos_id"),
                        bytes(f, "request_id"), bytes(f, "nonce"));
            case "log_entry_close":
                return LogEntry.closeBody(bytes(f, "batch_id"), f.get("entry_no").getAsLong(), bytes(f, "prev_hash"),
                        f.get("running_total").getAsLong(), longs(f, "void_list"), f.get("time").getAsLong());
            case "acceptance_record":
                return AcceptanceRecord.body(bytes(f, "entry_hash"), bytes(f, "batch_id"),
                        f.get("entry_no").getAsLong(), bytes(f, "merchant_ref"), bytes(f, "pos_id"),
                        f.get("accepted_at").getAsLong(), f.get("sync_seq").getAsLong());
            case "key_list": {
                List<KeyList.Entry> entries = new ArrayList<>();
                for (JsonElement k : f.getAsJsonArray("keys")) {
                    JsonObject o = k.getAsJsonObject();
                    entries.add(new KeyList.Entry(bytes(o, "key_id"), P256.encodePublicKey(pub(o.get("key").getAsString())),
                            TrustedKeys.Purpose.valueOf(o.get("purpose").getAsString()), o.get("revoked").getAsBoolean()));
                }
                return KeyList.body(f.get("list_version").getAsLong(), f.get("issued_at").getAsLong(), entries,
                        bytes(f, "root_key_id"));
            }
            case "merchant_sync":
                return MerchantSync.body(bytes(f, "merchant_ref"), bytes(f, "pos_id"), bytes(f, "nonce"),
                        f.get("sync_seq").getAsLong(), f.get("server_time").getAsLong(),
                        f.get("offline_limit").getAsLong(), byteList(f, "blocked_customers"),
                        byteList(f, "blocked_batches"), bytes(f, "key_list"),
                        f.has("credential") ? bytes(f, "credential") : null, bytes(f, "issuer_key_id"));
            case "device_request":
                try {
                    return DeviceRequest.body(bytes(f, "device_id"), bytes(f, "nonce"), f.get("endpoint").getAsLong(),
                            (CborValue.Map) Cbor.decode(bytes(f, "payload")));
                } catch (CborException e) {
                    throw new IllegalArgumentException("bad payload in vector", e);
                }
            default:
                throw new IllegalArgumentException("unknown message " + type);
        }
    }

    private static void decodeAs(String type, Signed s) throws InvalidMessageException {
        switch (type) {
            case "batch_certificate":
                BatchCertificate.decode(s);
                break;
            case "freshness_stamp":
                FreshnessStamp.decode(s);
                break;
            case "merchant_credential":
                MerchantCredential.decode(s);
                break;
            case "payment_request":
                PaymentRequest.decode(s);
                break;
            case "log_entry_pay":
            case "log_entry_close":
                LogEntry.decode(s);
                break;
            case "acceptance_record":
                AcceptanceRecord.decode(s);
                break;
            case "device_request":
                DeviceRequest.decode(s);
                break;
            case "key_list":
                KeyList.verify(s, root());
                break;
            case "merchant_sync":
                MerchantSync.verify(s, root());
                break;
            default:
                throw new IllegalArgumentException("unknown message " + type);
        }
    }

    /** The root key the phones ship with: its ID and public key come from public-keys.json. */
    private static RootKey root() {
        try {
            JsonObject ids = VectorFiles.read(dir, VectorFiles.PUBLIC_KEYS_FILE).getAsJsonObject("issuer_key_ids");
            return new RootKey(unhex(ids.get("root").getAsString()), pub("root"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<byte[]> byteList(JsonObject f, String field) {
        List<byte[]> out = new ArrayList<>();
        for (JsonElement e : f.getAsJsonArray(field)) {
            out.add(unhex(e.getAsString()));
        }
        return out;
    }

    private static long[] longs(JsonObject f, String field) {
        JsonArray a = f.getAsJsonArray(field);
        long[] out = new long[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsLong();
        }
        return out;
    }
}
