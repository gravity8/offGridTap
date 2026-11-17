package com.offgridtap.protocol.verify;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Reading and writing the JSON test vectors. Shared by {@link VectorGenerator} and {@link VectorsTest}. */
final class VectorFiles {

    static final String[] KEY_NAMES = {
        "batch_issuer", "stamp_issuer", "merchant_issuer", "pos",
        "customer_1", "customer_2", "customer_3", "customer_4", "customer_5",
    };

    // serializeNulls: "now": null (no trusted time) must appear in the file, not vanish.
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping()
            .serializeNulls().create();

    private VectorFiles() {
    }

    // ---- files ----

    static File dir() {
        String d = System.getProperty("vectorsDir");
        if (d == null) {
            throw new IllegalStateException("system property vectorsDir not set");
        }
        return new File(d);
    }

    static JsonObject read(File dir, String name) throws IOException {
        return JsonParser.parseString(new String(Files.readAllBytes(new File(dir, name).toPath()),
                StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static void write(File dir, String name, JsonObject json) throws IOException {
        Files.write(new File(dir, name).toPath(), (GSON.toJson(json) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    // ---- hex ----

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x & 0xff));
        }
        return sb.toString();
    }

    static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    static byte[] bytes(JsonObject o, String field) {
        return unhex(o.get(field).getAsString());
    }

    // ---- keys ----

    static JsonObject keysJson(List<KeyPair> keys) {
        JsonObject root = new JsonObject();
        root.addProperty("warning", "TEST KEYS ONLY. Published on purpose. Never use them anywhere real.");
        JsonObject ks = new JsonObject();
        for (int i = 0; i < KEY_NAMES.length; i++) {
            JsonObject k = new JsonObject();
            BigInteger s = ((ECPrivateKey) keys.get(i).getPrivate()).getS();
            k.addProperty("private_scalar", hex(fixed32(s)));
            k.addProperty("public_key", hex(P256.encodePublicKey((ECPublicKey) keys.get(i).getPublic())));
            ks.add(KEY_NAMES[i], k);
        }
        root.add("keys", ks);
        JsonObject ids = new JsonObject();
        ids.addProperty("batch_issuer", hex(Fixture.BATCH_KEY_ID));
        ids.addProperty("stamp_issuer", hex(Fixture.STAMP_KEY_ID));
        ids.addProperty("merchant_issuer", hex(Fixture.MERCHANT_KEY_ID));
        root.add("issuer_key_ids", ids);
        return root;
    }

    static List<KeyPair> keysFrom(JsonObject root) throws Exception {
        JsonObject ks = root.getAsJsonObject("keys");
        ECParameterSpec params = p256Params();
        List<KeyPair> out = new ArrayList<>();
        for (String name : KEY_NAMES) {
            JsonObject k = ks.getAsJsonObject(name);
            PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(
                    new ECPrivateKeySpec(new BigInteger(1, bytes(k, "private_scalar")), params));
            ECPublicKey pub = P256.decodePublicKey(bytes(k, "public_key"));
            out.add(new KeyPair(pub, priv));
        }
        return out;
    }

    static JsonArray trustedKeysJson(Fixture f, boolean batchKeyRevoked) {
        JsonArray a = new JsonArray();
        a.add(trustedKey(Fixture.BATCH_KEY_ID, f.batchIssuer, "BATCH", batchKeyRevoked));
        a.add(trustedKey(Fixture.STAMP_KEY_ID, f.stampIssuer, "STAMP", false));
        a.add(trustedKey(Fixture.MERCHANT_KEY_ID, f.merchantIssuer, "MERCHANT", false));
        return a;
    }

    static TrustedKeys trustedKeysFrom(JsonArray a) throws Exception {
        TrustedKeys.Builder b = TrustedKeys.builder();
        for (JsonElement e : a) {
            JsonObject k = e.getAsJsonObject();
            byte[] id = bytes(k, "key_id");
            ECPublicKey pub = P256.decodePublicKey(bytes(k, "public_key"));
            Purpose purpose = Purpose.valueOf(k.get("purpose").getAsString());
            if (k.get("revoked").getAsBoolean()) {
                b.addRevoked(id, pub, purpose);
            } else {
                b.add(id, pub, purpose);
            }
        }
        return b.build();
    }

    private static JsonObject trustedKey(byte[] id, KeyPair kp, String purpose, boolean revoked) {
        JsonObject k = new JsonObject();
        k.addProperty("key_id", hex(id));
        k.addProperty("public_key", hex(P256.encodePublicKey((ECPublicKey) kp.getPublic())));
        k.addProperty("purpose", purpose);
        k.addProperty("revoked", revoked);
        return k;
    }

    // ---- merchant context ----

    static JsonObject merchantContextJson(Fixture f, Fixture.Ctx ctx, JsonArray trustedKeys) {
        JsonObject c = new JsonObject();
        c.add("trusted_keys", trustedKeys);
        c.addProperty("merchant_ref", hex(Fixture.MERCHANT));
        c.addProperty("pos_id", hex(Fixture.POS));
        if (ctx.now == null) {
            c.add("now", JsonNull.INSTANCE);
        } else {
            c.addProperty("now", ctx.now);
        }
        c.addProperty("last_sync_at", ctx.lastSyncAt);
        c.addProperty("blocked", ctx.blocked);
        c.addProperty("accepted_since_sync", ctx.acceptedSinceSync);
        c.addProperty("offline_limit", ctx.offlineLimit);
        if (ctx.state == null) {
            c.addProperty("request_state", "none");
        } else {
            c.addProperty("request_state", ctx.state.isAccepted() ? "accepted" : "open");
            c.addProperty("request", hex(f.request.encoded()));
            if (ctx.state.isAccepted()) {
                c.addProperty("accepted_entry", hex(ctx.state.acceptedEntry().encoded()));
                c.addProperty("stored_acceptance", hex(ctx.state.storedAcceptance().encoded()));
            }
        }
        return c;
    }

    static MerchantContext merchantContextFrom(JsonObject c) throws Exception {
        TrustedKeys keys = trustedKeysFrom(c.getAsJsonArray("trusted_keys"));
        Long now = c.get("now").isJsonNull() ? null : c.get("now").getAsLong();
        final boolean blocked = c.get("blocked").getAsBoolean();
        String stateName = c.get("request_state").getAsString();
        RequestState state = null;
        if (!stateName.equals("none")) {
            PaymentRequest req = PaymentRequest.decode(Signed.decode(bytes(c, "request")));
            state = stateName.equals("open")
                    ? RequestState.open(req)
                    : RequestState.accepted(req, Signed.decode(bytes(c, "accepted_entry")),
                            Signed.decode(bytes(c, "stored_acceptance")));
        }
        final RequestState s = state;
        return new MerchantContext(keys, bytes(c, "merchant_ref"), bytes(c, "pos_id"), now,
                c.get("last_sync_at").getAsLong(),
                (customer, batch) -> blocked,
                requestId -> s != null && Arrays.equals(requestId, s.request().requestId()) ? s : null,
                c.get("accepted_since_sync").getAsLong(), c.get("offline_limit").getAsLong());
    }

    // ---- helpers ----

    private static ECParameterSpec p256Params() throws Exception {
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        return p.getParameterSpec(ECParameterSpec.class);
    }

    private static byte[] fixed32(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[32];
        int start = Math.max(0, b.length - 32);
        System.arraycopy(b, start, out, 32 - (b.length - start), b.length - start);
        return out;
    }
}
