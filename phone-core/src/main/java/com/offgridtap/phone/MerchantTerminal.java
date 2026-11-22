package com.offgridtap.phone;

import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.MerchantSync;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.verify.MerchantContext;
import com.offgridtap.protocol.verify.MerchantVerifier;
import com.offgridtap.protocol.verify.Reason;
import com.offgridtap.protocol.verify.RequestState;
import com.offgridtap.protocol.verify.Result;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.TreeMap;
import java.util.function.ToLongFunction;

/**
 * One merchant POS: issues payment requests, decides on tap-2 bundles with
 * {@link MerchantVerifier}, signs acceptances, and keeps the claims to upload.
 *
 * <p>An acceptance is handed out only after it, the window total and the claim are saved. An
 * exact re-send of an accepted entry gets the stored acceptance back and is not counted again.
 */
public final class MerchantTerminal {

    private static final class RequestRecord {
        final Signed requestEnvelope;
        final PaymentRequest request;
        Signed acceptedEntry;
        Signed acceptance;

        RequestRecord(Signed requestEnvelope, PaymentRequest request, Signed acceptedEntry, Signed acceptance) {
            this.requestEnvelope = requestEnvelope;
            this.request = request;
            this.acceptedEntry = acceptedEntry;
            this.acceptance = acceptance;
        }

        RequestState state() {
            return acceptedEntry == null
                    ? RequestState.open(request)
                    : RequestState.accepted(request, acceptedEntry, acceptance);
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final BlobStore store;
    private final Signer pos;
    private final Clock clock;
    private final RootKey root;

    private Signed credentialEnvelope;
    private MerchantCredential credential;
    private Signed keyList;
    private long keyListVersion;
    private long syncSeq;
    private TrustedKeys trusted;
    private Long lastSyncAt;
    private long offlineLimit;
    private long acceptedSinceSync;
    private List<byte[]> blocked = new ArrayList<>();
    private LinkedHashMap<String, RequestRecord> requests = new LinkedHashMap<>();
    private List<Platform.Claim> outbox = new ArrayList<>();

    /**
     * A request older than the longest a batch stays offline-usable (48 h since its last stamp)
     * can never be accepted again, so it is dropped; the map is also hard-capped so a busy POS
     * never grows its saved state without bound.
     */
    static final long REQUEST_RETENTION_SECONDS = MerchantVerifier.STAMP_MAX_AGE_SECONDS;
    static final int MAX_REQUESTS = 512;

    private MerchantTerminal(BlobStore store, Signer pos, Clock clock, RootKey root) {
        this.store = store;
        this.pos = pos;
        this.clock = clock;
        this.root = root;
    }

    /**
     * Opens the terminal from its last saved state. {@code root} is the OffGridTap root key
     * shipped with the app for this environment; every sync answer must chain up to it.
     */
    public static MerchantTerminal open(BlobStore store, Signer pos, Clock clock, RootKey root) throws IOException {
        MerchantTerminal t = new MerchantTerminal(store, pos, clock, root);
        t.load();
        return t;
    }

    /** Installs this POS's merchant credential (issued by OffGridTap at merchant onboarding). */
    public synchronized PhoneResult<MerchantCredential> provision(byte[] credentialBytes) {
        try {
            Signed env = Signed.decode(credentialBytes);
            MerchantCredential c = MerchantCredential.decode(env);
            Signed previousEnv = credentialEnvelope;
            MerchantCredential previous = credential;
            credentialEnvelope = env;
            credential = c;
            if (!commit()) {
                credentialEnvelope = previousEnv;
                credential = previous;
                return PhoneResult.failed(PhoneResult.Error.STORAGE);
            }
            return PhoneResult.ok(c);
        } catch (InvalidMessageException e) {
            return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
        }
    }

    /**
     * Online: uploads pending claims, then syncs keys, block list, limit and time. A new sync
     * window starts only after the previous window's claims are uploaded.
     *
     * <p>The answer is used only if it chains up to the root key (key list signed by the root,
     * answer signed by a sync key from that list), echoes this request's nonce, names this POS,
     * carries a higher sync sequence and a key list no older than the one held. Otherwise
     * nothing changes, and the terminal goes stale 12 h after its last good sync.
     */
    public synchronized PhoneResult<MerchantSync> sync(Platform platform) {
        if (credential == null) {
            return PhoneResult.failed(PhoneResult.Error.NO_BATCH);
        }
        MerchantSync s;
        byte[] nonce;
        try {
            if (!outbox.isEmpty()) {
                platform.uploadClaims(outbox);
            }
            nonce = platform.challenge();
            TreeMap<Long, CborValue> payload = new TreeMap<>();
            payload.put(0L, new CborValue.Bytes(credential.merchantRef()));
            byte[] body = DeviceRequest.body(credential.posId(), nonce, DeviceRequest.MERCHANT_SYNC,
                    new CborValue.Map(payload));
            Signed request = Signed.of(body, pos.sign(body));
            s = MerchantSync.verify(Signed.decode(platform.merchantSync(request.encoded())), root);
        } catch (IOException e) {
            return PhoneResult.failed(PhoneResult.Error.NETWORK);
        } catch (GeneralSecurityException e) {
            return PhoneResult.failed(PhoneResult.Error.KEY_STORE);
        } catch (InvalidMessageException | IllegalArgumentException e) {
            return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
        }
        if (!Arrays.equals(s.nonce(), nonce) || !Arrays.equals(s.merchantRef(), credential.merchantRef())
                || !Arrays.equals(s.posId(), credential.posId()) || s.syncSeq() <= syncSeq
                || s.keyList().version() < keyListVersion) {
            return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
        }
        Signed renewed = null;
        MerchantCredential renewedCredential = null;
        if (s.credential() != null) {
            try {
                renewedCredential = MerchantCredential.decode(s.credential());
                ECPublicKey issuer = s.keyList().trustedKeys().keyFor(renewedCredential.issuerKeyId(),
                        TrustedKeys.Purpose.MERCHANT);
                if (issuer == null || !s.credential().isSignedBy(issuer)
                        || !Arrays.equals(renewedCredential.merchantRef(), credential.merchantRef())
                        || !Arrays.equals(renewedCredential.posId(), credential.posId())
                        || !renewedCredential.posKey().equals(credential.posKey())) {
                    return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
                }
                renewed = s.credential();
            } catch (InvalidMessageException e) {
                return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
            }
        }
        clock.synced(s.serverTime());
        keyList = s.keyList().envelope();
        keyListVersion = s.keyList().version();
        trusted = s.keyList().trustedKeys();
        syncSeq = s.syncSeq();
        lastSyncAt = s.serverTime();
        offlineLimit = s.offlineLimit();
        acceptedSinceSync = 0;
        pruneRequests();
        blocked = new ArrayList<>(s.blockedCustomers());
        blocked.addAll(s.blockedBatches());
        if (renewed != null) {
            credentialEnvelope = renewed;
            credential = renewedCredential;
        }
        outbox = new ArrayList<>();
        if (!commit()) {
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        return PhoneResult.ok(s);
    }

    /** Starts a sale: signs a request for {@code amount} kobo and returns the tap-1 message. */
    public synchronized PhoneResult<byte[]> newRequest(long amount) {
        if (credential == null) {
            return PhoneResult.failed(PhoneResult.Error.NO_BATCH);
        }
        byte[] requestId = randomBytes(16);
        Long now = clock.trustedNow();
        byte[] body = PaymentRequest.body(credential.merchantRef(), credential.posId(), requestId, amount,
                randomBytes(16), now != null ? now : clock.wallTime());
        try {
            Signed env = Signed.of(body, pos.sign(body));
            RequestRecord rec = new RequestRecord(env, PaymentRequest.decode(env), null, null);
            pruneRequests();
            requests.put(hex(requestId), rec);
            if (!commit()) {
                return PhoneResult.failed(PhoneResult.Error.STORAGE);
            }
            return PhoneResult.ok(PaymentBundle.encodeRequest(credentialEnvelope, env));
        } catch (GeneralSecurityException | InvalidMessageException e) {
            return PhoneResult.failed(PhoneResult.Error.KEY_STORE);
        }
    }

    /**
     * Tap 2: decides on the customer's bundle. Returns the acceptance record to send back: a new
     * one, or the stored one for an exact re-send.
     */
    public synchronized PhoneResult<Signed> handleBundle(byte[] bundle) {
        if (trusted == null || lastSyncAt == null) {
            return PhoneResult.declined(Reason.MERCHANT_NOT_SYNCED);
        }
        Long now = clock.trustedNow();
        MerchantContext ctx = new MerchantContext(trusted, credential.merchantRef(), credential.posId(), now,
                lastSyncAt, this::isBlocked, this::findRequest, acceptedSinceSync, offlineLimit);
        Result<MerchantVerifier.Decision> r = MerchantVerifier.verify(bundle, ctx);
        if (!r.isOk()) {
            return PhoneResult.declined(r.reason());
        }
        MerchantVerifier.Decision d = r.value();
        if (d.isResend()) {
            return PhoneResult.ok(d.storedAcceptance());
        }
        LogEntry entry = d.entry();
        byte[] body = AcceptanceRecord.body(entry.envelope().hash(), entry.batchId(), entry.entryNo(),
                credential.merchantRef(), credential.posId(), now, syncSeq);
        Signed acceptance;
        try {
            acceptance = Signed.of(body, pos.sign(body));
        } catch (GeneralSecurityException | InvalidMessageException e) {
            return PhoneResult.failed(PhoneResult.Error.KEY_STORE);
        }
        RequestRecord rec = requests.get(hex(entry.requestId()));
        rec.acceptedEntry = entry.envelope();
        rec.acceptance = acceptance;
        acceptedSinceSync += entry.amount();
        outbox.add(new Platform.Claim(bundle, acceptance.encoded()));
        if (!commit()) {
            // Not saved, so not handed out: the customer keeps the entry PENDING and may re-send.
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        return PhoneResult.ok(acceptance);
    }

    /** Online: uploads accepted claims without a full sync. */
    public synchronized PhoneResult<Integer> uploadClaims(Platform platform) {
        if (outbox.isEmpty()) {
            return PhoneResult.failed(PhoneResult.Error.NOTHING_TO_UPLOAD);
        }
        try {
            platform.uploadClaims(outbox);
        } catch (IOException e) {
            return PhoneResult.failed(PhoneResult.Error.NETWORK);
        }
        int n = outbox.size();
        List<Platform.Claim> previous = outbox;
        outbox = new ArrayList<>();
        if (!commit()) {
            outbox = previous;
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        return PhoneResult.ok(n);
    }

    // ---- read-only views ----

    public synchronized long acceptedSinceSync() {
        return acceptedSinceSync;
    }

    public synchronized int pendingClaims() {
        return outbox.size();
    }

    /** The claims waiting to be uploaded, oldest first. */
    public synchronized List<Platform.Claim> claims() {
        return new ArrayList<>(outbox);
    }

    public synchronized MerchantCredential credential() {
        return credential;
    }

    // ---- internals ----

    private boolean isBlocked(byte[] customerRef, byte[] batchId) {
        for (byte[] b : blocked) {
            if (Arrays.equals(b, customerRef) || Arrays.equals(b, batchId)) {
                return true;
            }
        }
        return false;
    }

    private RequestState findRequest(byte[] requestId) {
        RequestRecord rec = requests.get(hex(requestId));
        return rec == null ? null : rec.state();
    }

    /** Drops stale requests and caps the map, so saved state never grows without bound. */
    private void pruneRequests() {
        prune(requests, r -> r.request.createdAt(), clock.trustedNow(), REQUEST_RETENTION_SECONDS, MAX_REQUESTS);
    }

    /**
     * Removes entries older than {@code retention} (only when the trusted time is known) and then,
     * if more than {@code max} remain, evicts the oldest first (insertion order). Visible for
     * testing. A pruned accepted request only loses its re-send copy, never a claim: claims live
     * in the outbox.
     */
    static <T> void prune(LinkedHashMap<String, T> map, ToLongFunction<T> createdAt, Long now,
            long retention, int max) {
        if (now != null) {
            map.values().removeIf(v -> now - createdAt.applyAsLong(v) > retention);
        }
        int excess = map.size() - max;
        if (excess > 0) {
            java.util.Iterator<String> it = map.keySet().iterator();
            for (int i = 0; i < excess && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
    }

    // ---- persistence ----

    private static final long K_VERSION = 0;
    private static final long K_CREDENTIAL = 1;
    private static final long K_KEYS = 2;
    private static final long K_LAST_SYNC = 3;
    private static final long K_LIMIT = 4;
    private static final long K_ACCEPTED = 5;
    private static final long K_BLOCKED = 6;
    private static final long K_REQUESTS = 7;
    private static final long K_OUTBOX = 8;
    private static final long K_SYNC_SEQ = 9;
    private static final long K_KEY_LIST_VERSION = 10;

    private boolean commit() {
        try {
            store.save(encode());
            return true;
        } catch (IOException e) {
            try {
                load();
            } catch (IOException reloadFailed) {
                // Keep the in-memory state; every later commit will fail too.
            }
            return false;
        }
    }

    private byte[] encode() {
        Snapshot.Writer w = new Snapshot.Writer()
                .uint(K_VERSION, 2)
                .bytes(K_CREDENTIAL, credentialEnvelope == null ? null : credentialEnvelope.encoded())
                .bytes(K_KEYS, keyList == null ? null : keyList.encoded())
                .uint(K_SYNC_SEQ, syncSeq)
                .uint(K_KEY_LIST_VERSION, keyListVersion)
                .uint(K_LIMIT, offlineLimit)
                .uint(K_ACCEPTED, acceptedSinceSync)
                .value(K_BLOCKED, Snapshot.bytesArray(blocked));
        if (lastSyncAt != null) {
            w.uint(K_LAST_SYNC, lastSyncAt);
        }
        List<CborValue> rs = new ArrayList<>();
        for (RequestRecord r : requests.values()) {
            rs.add(new Snapshot.Writer()
                    .bytes(0, r.requestEnvelope.encoded())
                    .bytes(1, r.acceptedEntry == null ? null : r.acceptedEntry.encoded())
                    .bytes(2, r.acceptance == null ? null : r.acceptance.encoded())
                    .build());
        }
        w.value(K_REQUESTS, Snapshot.array(rs));
        List<CborValue> cs = new ArrayList<>();
        for (Platform.Claim c : outbox) {
            cs.add(new Snapshot.Writer().bytes(0, c.bundle).bytes(1, c.acceptance).build());
        }
        w.value(K_OUTBOX, Snapshot.array(cs));
        return w.encode();
    }

    private void load() throws IOException {
        byte[] bytes = store.load();
        credentialEnvelope = null;
        credential = null;
        keyList = null;
        keyListVersion = 0;
        syncSeq = 0;
        trusted = null;
        lastSyncAt = null;
        offlineLimit = 0;
        acceptedSinceSync = 0;
        blocked = new ArrayList<>();
        requests = new LinkedHashMap<>();
        outbox = new ArrayList<>();
        if (bytes == null) {
            return;
        }
        Snapshot.Reader r = Snapshot.Reader.decode(bytes);
        if (r.uint(K_VERSION) != 2) {
            throw new IOException("unsupported terminal snapshot version");
        }
        try {
            if (r.has(K_CREDENTIAL)) {
                credentialEnvelope = Signed.decode(r.bytes(K_CREDENTIAL));
                credential = MerchantCredential.decode(credentialEnvelope);
            }
            if (r.has(K_KEYS)) {
                keyList = Signed.decode(r.bytes(K_KEYS));
                trusted = KeyList.verify(keyList, root).trustedKeys();
            }
            syncSeq = r.uint(K_SYNC_SEQ);
            keyListVersion = r.uint(K_KEY_LIST_VERSION);
            lastSyncAt = r.has(K_LAST_SYNC) ? r.uint(K_LAST_SYNC) : null;
            offlineLimit = r.uint(K_LIMIT);
            acceptedSinceSync = r.uint(K_ACCEPTED);
            blocked = r.bytesList(K_BLOCKED);
            for (Snapshot.Reader q : r.maps(K_REQUESTS)) {
                Signed env = Signed.decode(q.bytes(0));
                byte[] e = q.bytesOrNull(1);
                byte[] a = q.bytesOrNull(2);
                PaymentRequest pr = PaymentRequest.decode(env);
                requests.put(hex(pr.requestId()), new RequestRecord(env, pr,
                        e == null ? null : Signed.decode(e), a == null ? null : Signed.decode(a)));
            }
            for (Snapshot.Reader c : r.maps(K_OUTBOX)) {
                outbox.add(new Platform.Claim(c.bytes(0), c.bytes(1)));
            }
        } catch (InvalidMessageException e) {
            throw new IOException("corrupt terminal snapshot", e);
        }
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x & 0xff));
        }
        return sb.toString();
    }
}
