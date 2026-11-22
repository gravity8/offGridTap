package com.offgridtap.simulator;

import com.offgridtap.phone.Platform;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.Signed;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * The simulator's client for the real platform (docs/api.md). A software device key stands in
 * for the phone's attested Keystore key, so the platform must run in its sandbox SIMULATOR
 * attestation mode.
 *
 * <p>Issuing only (Phase 2). Claims and merchant sync with block list and limits are Phases 3
 * and 4: {@link #uploadLog} and {@link #uploadClaims} fail.
 */
public final class HttpPlatform implements Platform {

    /** A non-2xx answer, with the platform's error code. */
    public static final class PlatformError extends IOException {
        public final int status;
        public final String code;

        PlatformError(int status, String code) {
            super("HTTP " + status + " " + code);
            this.status = status;
            this.code = code;
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final SoftwareSigner deviceKey = new SoftwareSigner();
    private byte[] deviceId;
    private byte[] customerRef;

    public HttpPlatform(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    // ---- enrolment (not part of the Platform interface yet) ----

    /** Enrols this simulated phone for the partner customer behind {@code partnerToken}. */
    public void enrol(String partnerToken) throws IOException {
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(partnerToken.getBytes(StandardCharsets.UTF_8)));
        p.put(2L, new CborValue.Bytes(P256.encodePublicKey(deviceKey.publicKey())));
        p.put(3L, new CborValue.Bytes(new byte[0]));
        CborValue.Map r = call("/v1/devices", signedRequest(DeviceRequest.NO_DEVICE, DeviceRequest.ENROL, p));
        deviceId = bytes(r, 0);
        customerRef = bytes(r, 1);
    }

    public byte[] customerRef() {
        return customerRef.clone();
    }

    public byte[] deviceId() {
        return deviceId.clone();
    }

    // ---- Platform ----

    /** A fresh one-time nonce: the keys' attestation challenge and the batch request's nonce. */
    @Override
    public byte[] challenge() throws IOException {
        return bytes(call("/v1/challenge", new byte[0]), 0);
    }

    @Override
    public BatchGrant requestBatch(byte[] challenge, long amount, List<SingleUseKeys.CreatedKey> keys)
            throws IOException {
        return requestBatchWithId(random(16), challenge, amount, keys);
    }

    /**
     * With an explicit request ID: retrying with the same ID returns the same batch. A retry
     * needs a new challenge (each is single use); the platform returns the stored batch before
     * looking at the keys.
     */
    public BatchGrant requestBatchWithId(byte[] requestId, byte[] challenge, long amount,
            List<SingleUseKeys.CreatedKey> keys) throws IOException {
        requireEnrolled();
        List<CborValue> ks = new ArrayList<>();
        for (SingleUseKeys.CreatedKey k : keys) {
            TreeMap<Long, CborValue> m = new TreeMap<>();
            m.put(0L, new CborValue.Bytes(P256.encodePublicKey(k.publicKey)));
            if (!k.attestationChain.isEmpty()) {
                List<CborValue> chain = new ArrayList<>();
                for (byte[] der : k.attestationChain) {
                    chain.add(new CborValue.Bytes(der));
                }
                m.put(1L, new CborValue.Array(chain));
            }
            ks.add(new CborValue.Map(m));
        }
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(requestId));
        p.put(1L, new CborValue.Uint(amount));
        p.put(2L, new CborValue.Array(ks));
        p.put(3L, new CborValue.Bytes(new byte[0]));
        CborValue.Map r = call("/v1/batches", signedRequest(deviceId, challenge, DeviceRequest.REQUEST_BATCH, p));
        return new BatchGrant(bytes(r, 0), bytes(r, 1), bytes(r, 2));
    }

    @Override
    public byte[] refreshStamp(byte[] batchId) throws IOException {
        requireEnrolled();
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(batchId));
        return bytes(call("/v1/batches/stamp", signedRequest(deviceId, DeviceRequest.REFRESH_STAMP, p)), 0);
    }

    @Override
    public void uploadLog(byte[] bundle, List<byte[]> acceptances) throws IOException {
        lastUpload = uploadLogCounting(bundle, acceptances);
    }

    /** Counts from the platform's answer: accepted, duplicates, refused, conflict (0/1). */
    public long[] uploadLogCounting(byte[] bundle, List<byte[]> acceptances) throws IOException {
        requireEnrolled();
        List<CborValue> accs = new ArrayList<>();
        for (byte[] a : acceptances) {
            accs.add(new CborValue.Bytes(a));
        }
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(bundle));
        p.put(1L, new CborValue.Array(accs));
        return counts(call("/v1/logs", signedRequest(deviceId, DeviceRequest.UPLOAD_LOG, p)));
    }

    /** The counts from the last {@link #uploadLog} or {@link #uploadClaims}. */
    public long[] lastUpload() {
        return lastUpload.clone();
    }

    private long[] lastUpload = new long[4];

    /** Sends the POS-signed sync request; returns the platform's signed sync answer. */
    @Override
    public byte[] merchantSync(byte[] signedRequest) throws IOException {
        return bytes(call("/v1/merchants/sync", signedRequest), 0);
    }

    /**
     * Sandbox only, for dev tools: the platform's root key. A real app ships the root key
     * inside the build; fetching it over the network trusts whoever answers.
     */
    public RootKey sandboxRootKey() throws IOException {
        CborValue.Map r = decode(send(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/keys/root")).GET()));
        try {
            return new RootKey(bytes(r, 0), P256.decodePublicKey(bytes(r, 1)));
        } catch (java.security.InvalidKeyException e) {
            throw new IOException("bad root key", e);
        }
    }

    @Override
    public void uploadClaims(List<Claim> claims) throws IOException {
        List<CborValue> items = new ArrayList<>();
        for (Claim c : claims) {
            TreeMap<Long, CborValue> m = new TreeMap<>();
            m.put(0L, new CborValue.Bytes(c.bundle));
            m.put(1L, new CborValue.Bytes(c.acceptance));
            items.add(new CborValue.Map(m));
        }
        TreeMap<Long, CborValue> body = new TreeMap<>();
        body.put(0L, new CborValue.Array(items));
        lastUpload = counts(call("/v1/claims", Cbor.encode(new CborValue.Map(body))));
    }

    private static long[] counts(CborValue.Map r) throws IOException {
        return new long[] {uint(r, 0), uint(r, 1), uint(r, 2), uint(r, 3)};
    }

    /** Sandbox only: a merchant credential signed by the platform's merchant key. */
    public byte[] provisionMerchant(byte[] merchantRef, byte[] posId, ECPublicKey posKey, String name) throws IOException {
        return provisionMerchant(merchantRef, posId, posKey, name, null);
    }

    /** As above, registering {@code settlementAccount} as where payouts go (null: a sandbox default). */
    public byte[] provisionMerchant(byte[] merchantRef, byte[] posId, ECPublicKey posKey, String name,
            String settlementAccount) throws IOException {
        TreeMap<Long, CborValue> m = new TreeMap<>();
        if (settlementAccount != null) {
            m.put(4L, new CborValue.Bytes(settlementAccount.getBytes(StandardCharsets.UTF_8)));
        }
        m.put(0L, new CborValue.Bytes(merchantRef));
        m.put(1L, new CborValue.Bytes(posId));
        m.put(2L, new CborValue.Bytes(P256.encodePublicKey(posKey)));
        m.put(3L, new CborValue.Bytes(name.getBytes(StandardCharsets.UTF_8)));
        return bytes(call("/v1/admin/merchants", Cbor.encode(new CborValue.Map(m))), 0);
    }

    // ---- requests ----

    /** Gets a fresh nonce and signs a DeviceRequest with the device key. */
    public byte[] signedRequest(byte[] device, long endpoint, TreeMap<Long, CborValue> payload) throws IOException {
        byte[] nonce = bytes(call("/v1/challenge", new byte[0]), 0);
        return signedRequest(device, nonce, endpoint, payload);
    }

    /** Signs with a given nonce (tests use this to replay one). */
    public byte[] signedRequest(byte[] device, byte[] nonce, long endpoint, TreeMap<Long, CborValue> payload)
            throws IOException {
        byte[] body = DeviceRequest.body(device, nonce, endpoint, new CborValue.Map(payload));
        try {
            return Signed.of(body, deviceKey.sign(body)).encoded();
        } catch (GeneralSecurityException | InvalidMessageException e) {
            throw new IOException("signing failed", e);
        }
    }

    /** POSTs a CBOR body and decodes the CBOR map answer. */
    public CborValue.Map call(String path, byte[] body) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/cbor")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        // The admin token goes only to admin routes, never to the phone endpoints.
        String adminToken = adminToken();
        if (path.startsWith("/v1/admin/") && adminToken != null) {
            b.header("X-OffGridTap-Admin-Token", adminToken);
        }
        return decode(send(b));
    }

    /** The sandbox admin token: system property {@code offgridtap.admin-token} or env OFFGRIDTAP_ADMINTOKEN. */
    static String adminToken() {
        String t = System.getProperty("offgridtap.admin-token", System.getenv("OFFGRIDTAP_ADMINTOKEN"));
        return t == null || t.isBlank() ? null : t;
    }

    private byte[] send(HttpRequest.Builder request) throws IOException {
        HttpResponse<byte[]> r;
        try {
            r = http.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        if (r.statusCode() / 100 != 2) {
            throw new PlatformError(r.statusCode(), r.headers().firstValue("X-OffGridTap-Error").orElse("UNKNOWN"));
        }
        return r.body();
    }

    // ---- decoding ----

    private static CborValue.Map decode(byte[] body) throws IOException {
        try {
            CborValue v = Cbor.decode(body);
            if (v instanceof CborValue.Map) {
                return (CborValue.Map) v;
            }
        } catch (CborException e) {
            throw new IOException("bad platform answer", e);
        }
        throw new IOException("bad platform answer");
    }

    private static byte[] bytes(CborValue.Map m, long key) throws IOException {
        CborValue v = m.get(key);
        if (!(v instanceof CborValue.Bytes)) {
            throw new IOException("bad platform answer: field " + key);
        }
        return ((CborValue.Bytes) v).value();
    }

    private static long uint(CborValue.Map m, long key) throws IOException {
        CborValue v = m.get(key);
        if (!(v instanceof CborValue.Uint)) {
            throw new IOException("bad platform answer: field " + key);
        }
        return ((CborValue.Uint) v).value();
    }

    private void requireEnrolled() throws IOException {
        if (deviceId == null) {
            throw new IOException("not enrolled");
        }
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
