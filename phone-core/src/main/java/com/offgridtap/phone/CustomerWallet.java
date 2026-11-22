package com.offgridtap.phone;

import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.verify.CustomerVerifier;
import com.offgridtap.protocol.verify.Reason;
import com.offgridtap.protocol.verify.Result;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The customer's offline money: one Model C batch, its log, and the payment in progress.
 *
 * <p>Every public method holds the wallet lock, so "build entry → sign → save PENDING" can never
 * run twice at once. State is saved before anything leaves the phone. If the process dies
 * between the hardware signing and the save, that key is spent with no stored entry; the next
 * signature attempt finds the key used and marks the batch {@link Status#BROKEN} (no offline use;
 * the platform's timed release returns the held money). Nothing was sent, so no money is at risk.
 */
public final class CustomerWallet {

    public enum Status { NONE, ACTIVE, CLOSED, BROKEN }

    public enum EntryStatus { PENDING, ACCEPTED, VOIDED }

    /** One entry of the log as this phone holds it. */
    public static final class EntryRecord {
        final Signed envelope;
        final LogEntry entry;
        EntryStatus status;
        Signed acceptance;

        EntryRecord(Signed envelope, LogEntry entry, EntryStatus status, Signed acceptance) {
            this.envelope = envelope;
            this.entry = entry;
            this.status = status;
            this.acceptance = acceptance;
        }

        public LogEntry entry() {
            return entry;
        }

        public EntryStatus status() {
            return status;
        }

        /** The merchant's acceptance record for this entry, or null if none is held. */
        public byte[] acceptanceBytes() {
            return acceptance == null ? null : acceptance.encoded();
        }
    }

    /**
     * What the payer must see before authenticating: the exact amount and the merchant name from
     * the OffGridTap-signed merchant credential, both verified at tap 1. Read-only snapshot.
     */
    public static final class PendingRequest {
        private final long amount;
        private final byte[] merchantName;
        private final byte[] merchantRef;
        private final byte[] requestId;
        private final boolean signed;

        PendingRequest(long amount, byte[] merchantName, byte[] merchantRef, byte[] requestId, boolean signed) {
            this.amount = amount;
            this.merchantName = merchantName.clone();
            this.merchantRef = merchantRef.clone();
            this.requestId = requestId.clone();
            this.signed = signed;
        }

        /** Kobo, exactly as the merchant requested. */
        public long amount() {
            return amount;
        }

        /** The merchant's display name (UTF-8), from its verified credential. */
        public byte[] merchantName() {
            return merchantName.clone();
        }

        public byte[] merchantRef() {
            return merchantRef.clone();
        }

        public byte[] requestId() {
            return requestId.clone();
        }

        /** True once the customer approved and entry j is signed, waiting for tap 2. */
        public boolean signed() {
            return signed;
        }
    }

    /** The payment request from tap 1, and the entry signed for it once approved. */
    private static final class Active {
        final byte[] tap1;
        final MerchantCredential credential;
        final PaymentRequest request;
        Integer entryNo;

        Active(byte[] tap1, MerchantCredential credential, PaymentRequest request, Integer entryNo) {
            this.tap1 = tap1;
            this.credential = credential;
            this.request = request;
            this.entryNo = entryNo;
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final BlobStore store;
    private final SingleUseKeys keys;
    private final Clock clock;
    private final RootKey root;

    private Status status;
    private String keyAlias;
    private Signed certEnvelope;
    private BatchCertificate cert;
    private Signed stamp;
    private Signed keyList;
    private TrustedKeys trusted;
    /** Highest key-list version accepted; survives the batch, so a key list can never roll back. */
    private long keyListVersion;
    private List<EntryRecord> entries;
    private Active active;

    private CustomerWallet(BlobStore store, SingleUseKeys keys, Clock clock, RootKey root) {
        this.store = store;
        this.keys = keys;
        this.clock = clock;
        this.root = root;
    }

    /**
     * Opens the wallet from its last saved state (or empty). {@code root} is the OffGridTap root
     * key shipped with the app for this environment: every other OffGridTap key must come in a
     * key list it signed.
     */
    public static CustomerWallet open(BlobStore store, SingleUseKeys keys, Clock clock, RootKey root)
            throws IOException {
        CustomerWallet w = new CustomerWallet(store, keys, clock, root);
        w.load();
        return w;
    }

    // ---- refill ----

    /**
     * Online: gets a challenge, creates n single-use keys attested with it, and asks the
     * platform for a Model C batch backed by a hold of {@code amount}. Checks the certificate
     * really is for these keys before using it.
     */
    public synchronized PhoneResult<BatchCertificate> refill(Platform platform, long amount, int n) {
        if (status != Status.NONE) {
            return PhoneResult.failed(errorFor(status));
        }
        byte[] challenge;
        try {
            challenge = platform.challenge();
        } catch (IOException e) {
            return PhoneResult.failed(PhoneResult.Error.NETWORK);
        }
        String alias = "batch-" + hex(randomBytes(8));
        List<SingleUseKeys.CreatedKey> created;
        try {
            created = keys.create(alias, n, challenge);
        } catch (SingleUseKeys.KeyStoreFailure e) {
            return PhoneResult.failed(PhoneResult.Error.KEY_STORE);
        }
        List<ECPublicKey> pubs = new ArrayList<>();
        for (SingleUseKeys.CreatedKey k : created) {
            pubs.add(k.publicKey);
        }
        Platform.BatchGrant grant;
        try {
            grant = platform.requestBatch(challenge, amount, created);
        } catch (IOException e) {
            keys.delete(alias);
            return PhoneResult.failed(PhoneResult.Error.NETWORK);
        }
        try {
            Signed kl = Signed.decode(grant.keyList);
            KeyList list = KeyList.verify(kl, root);
            if (list.version() < keyListVersion) {
                keys.delete(alias);
                return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
            }
            TrustedKeys tk = list.trustedKeys();
            Signed c = Signed.decode(grant.certificate);
            BatchCertificate bc = BatchCertificate.decode(c);
            Signed s = Signed.decode(grant.stamp);
            ECPublicKey batchKey = tk.keyFor(bc.issuerKeyId(), Purpose.BATCH);
            if (batchKey == null || !c.isSignedBy(batchKey) || bc.model() != BatchCertificate.Model.C
                    || !samePublicKeys(bc.keys(), pubs) || !stampValid(tk, bc, s)) {
                keys.delete(alias);
                return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
            }
            status = Status.ACTIVE;
            keyAlias = alias;
            certEnvelope = c;
            cert = bc;
            stamp = s;
            keyList = kl;
            keyListVersion = list.version();
            trusted = tk;
            entries = new ArrayList<>();
            active = null;
        } catch (InvalidMessageException e) {
            keys.delete(alias);
            return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
        }
        if (!commit()) {
            keys.delete(alias);
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        syncClock();
        return PhoneResult.ok(cert);
    }

    /** Online: replaces the freshness stamp, after checking it. */
    public synchronized PhoneResult<FreshnessStamp> refreshStamp(Platform platform) {
        if (status != Status.ACTIVE) {
            return PhoneResult.failed(errorFor(status));
        }
        try {
            Signed s = Signed.decode(platform.refreshStamp(cert.batchId()));
            if (!stampValid(trusted, cert, s)) {
                return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
            }
            Signed previous = stamp;
            stamp = s;
            if (!commit()) {
                stamp = previous;
                return PhoneResult.failed(PhoneResult.Error.STORAGE);
            }
            syncClock();
            return PhoneResult.ok(FreshnessStamp.decode(s));
        } catch (IOException e) {
            return PhoneResult.failed(PhoneResult.Error.NETWORK);
        } catch (InvalidMessageException e) {
            return PhoneResult.failed(PhoneResult.Error.PLATFORM_MISMATCH);
        }
    }

    // ---- paying ----

    /** Tap 1: checks the merchant's request. On success the app shows the merchant name and amount. */
    public synchronized PhoneResult<CustomerVerifier.VerifiedRequest> receiveRequest(byte[] tap1) {
        if (status != Status.ACTIVE) {
            return PhoneResult.failed(errorFor(status));
        }
        Result<CustomerVerifier.VerifiedRequest> r = CustomerVerifier.verifyRequest(tap1, trusted,
                clock.trustedNow(), room(), nextEntryNo(), cert.keyCount());
        if (!r.isOk()) {
            return PhoneResult.declined(r.reason());
        }
        // A new request replaces the previous one. If that one was signed but never accepted, it
        // stays PENDING and the next entry's void list names it.
        Active previous = active;
        active = new Active(tap1.clone(), r.value().credential(), r.value().request(), null);
        if (!commit()) {
            active = previous;
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        return PhoneResult.ok(r.value());
    }

    /**
     * After the device PIN or biometric: signs entry j for the current request and saves it as
     * PENDING before anything is sent. Calling it again for the same request returns the same
     * entry; it never signs a second one.
     */
    public synchronized PhoneResult<LogEntry> approve() {
        if (status != Status.ACTIVE) {
            return PhoneResult.failed(errorFor(status));
        }
        if (active == null) {
            return PhoneResult.failed(PhoneResult.Error.NO_REQUEST);
        }
        if (active.entryNo != null) {
            return PhoneResult.ok(entries.get(active.entryNo - 1).entry);
        }
        PaymentRequest req = active.request;
        int j = nextEntryNo();
        if (req.amount() > room()) {
            return PhoneResult.declined(Reason.INSUFFICIENT_ROOM);
        }
        if (j >= cert.keyCount()) {
            return PhoneResult.declined(Reason.NO_PAY_KEY_LEFT);
        }
        long[] voids = pendingEntryNumbers();
        byte[] body = LogEntry.payBody(cert.batchId(), j, prevHash(), req.amount(), lastTotal() + req.amount(),
                voids, clock.wallTime(), req.merchantRef(), req.posId(), req.requestId(), req.nonce());
        PhoneResult<EntryRecord> signed = signAndRecord(j, body);
        if (!signed.isOk()) {
            return PhoneResult.failed(signed.error());
        }
        return PhoneResult.ok(signed.value().entry);
    }

    /** Tap 2 payload (certificate, stamp, entries 1..j), or null if nothing is waiting to be sent. */
    public synchronized byte[] tap2Bundle() {
        EntryRecord pending = activePendingEntry();
        if (pending == null) {
            return null;
        }
        List<Signed> log = new ArrayList<>();
        for (int i = 0; i < pending.entry.entryNo(); i++) {
            log.add(entries.get(i).envelope);
        }
        return PaymentBundle.encode(certEnvelope, stamp, log);
    }

    /** Request ID of the signed entry waiting for tap 2, or null. Reported in the SELECT answer. */
    public synchronized byte[] waitingRequestId() {
        EntryRecord pending = activePendingEntry();
        return pending == null ? null : pending.entry.requestId();
    }

    /**
     * End of tap 2: only a genuine acceptance of exactly our entry j marks it ACCEPTED. Anything
     * else leaves it PENDING.
     */
    public synchronized PhoneResult<AcceptanceRecord> receiveAcceptance(byte[] acceptanceBytes) {
        EntryRecord pending = activePendingEntry();
        if (pending == null) {
            return PhoneResult.failed(PhoneResult.Error.NO_REQUEST);
        }
        Result<AcceptanceRecord> r = CustomerVerifier.verifyAcceptance(acceptanceBytes, active.credential,
                pending.envelope);
        if (!r.isOk()) {
            return PhoneResult.declined(r.reason());
        }
        Active previous = active;
        pending.status = EntryStatus.ACCEPTED;
        pending.acceptance = r.value().envelope();
        active = null;
        if (!commit()) {
            pending.status = EntryStatus.PENDING;
            pending.acceptance = null;
            active = previous;
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        return PhoneResult.ok(r.value());
    }

    // ---- closing and uploading ----

    /**
     * Online: signs a CLOSE entry. It chains onto every earlier entry, so it reveals every
     * payment, and the platform can release the unused room (L − final total) at once.
     */
    public synchronized PhoneResult<LogEntry> close() {
        if (status != Status.ACTIVE) {
            return PhoneResult.failed(errorFor(status));
        }
        int j = nextEntryNo();
        if (j > cert.keyCount()) {
            return PhoneResult.failed(PhoneResult.Error.BATCH_BROKEN);
        }
        byte[] body = LogEntry.closeBody(cert.batchId(), j, prevHash(), lastTotal(), pendingEntryNumbers(),
                clock.wallTime());
        // CLOSED is saved in the same snapshot as the CLOSE entry, so no crash can leave a
        // closed log in a wallet that still thinks it can pay.
        Active previous = active;
        active = null;
        status = Status.CLOSED;
        PhoneResult<EntryRecord> signed = signAndRecord(j, body);
        if (!signed.isOk()) {
            if (signed.error() == PhoneResult.Error.KEY_STORE) {
                // Nothing was signed or saved: undo. (BROKEN and STORAGE already left the
                // saved state in charge.)
                status = Status.ACTIVE;
                active = previous;
            }
            return PhoneResult.failed(signed.error());
        }
        return PhoneResult.ok(signed.value().entry);
    }

    /**
     * Online: uploads the whole log and every acceptance held ("sync, don't close"). After a
     * closed batch is uploaded, its keys are deleted and the wallet is empty again.
     */
    public synchronized PhoneResult<Integer> upload(Platform platform) {
        if (status == Status.NONE || entries.isEmpty()) {
            return PhoneResult.failed(PhoneResult.Error.NOTHING_TO_UPLOAD);
        }
        List<Signed> log = new ArrayList<>();
        List<byte[]> acceptances = new ArrayList<>();
        for (EntryRecord e : entries) {
            log.add(e.envelope);
            if (e.acceptance != null) {
                acceptances.add(e.acceptance.encoded());
            }
        }
        try {
            platform.uploadLog(PaymentBundle.encode(certEnvelope, stamp, log), acceptances);
        } catch (IOException e) {
            return PhoneResult.failed(PhoneResult.Error.NETWORK);
        }
        if (status == Status.CLOSED) {
            String alias = keyAlias;
            clear();
            if (!commit()) {
                return PhoneResult.failed(PhoneResult.Error.STORAGE);
            }
            keys.delete(alias);
        }
        return PhoneResult.ok(log.size());
    }

    // ---- read-only views ----

    public synchronized Status status() {
        return status;
    }

    /**
     * The request delivered by tap 1 and not yet completed, or null. The app shows it ("Pay ₦X to
     * <merchant>") before asking for the PIN or fingerprint, then again while waiting for tap 2.
     */
    public synchronized PendingRequest pendingRequest() {
        if (active == null) {
            return null;
        }
        return new PendingRequest(active.request.amount(), active.credential.displayName(),
                active.credential.merchantRef(), active.request.requestId(), active.entryNo != null);
    }

    /** Kobo still spendable: L minus the running total (PENDING entries included). */
    public synchronized long room() {
        return cert == null ? 0 : cert.limit() - lastTotal();
    }

    public synchronized long limit() {
        return cert == null ? 0 : cert.limit();
    }

    public synchronized List<EntryRecord> entries() {
        return entries == null ? Collections.<EntryRecord>emptyList() : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    public synchronized BatchCertificate certificate() {
        return cert;
    }

    /** The whole log as a bundle (certificate, stamp, every entry), or null if there are no entries. */
    public synchronized byte[] logBundle() {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        List<Signed> log = new ArrayList<>();
        for (EntryRecord e : entries) {
            log.add(e.envelope);
        }
        return PaymentBundle.encode(certEnvelope, stamp, log);
    }

    // ---- internals ----

    /** Signs entry j with key j, records it PENDING, voids earlier pending entries, saves. */
    private PhoneResult<EntryRecord> signAndRecord(int j, byte[] body) {
        byte[] sig;
        try {
            sig = keys.sign(keyAlias, j, body);
        } catch (SingleUseKeys.KeyAlreadyUsed e) {
            status = Status.BROKEN;
            active = null;
            commit();
            return PhoneResult.failed(PhoneResult.Error.BATCH_BROKEN);
        } catch (SingleUseKeys.KeyStoreFailure e) {
            return PhoneResult.failed(PhoneResult.Error.KEY_STORE);
        }
        EntryRecord rec;
        try {
            Signed env = Signed.of(body, sig);
            rec = new EntryRecord(env, LogEntry.decode(env), EntryStatus.PENDING, null);
        } catch (InvalidMessageException e) {
            return PhoneResult.failed(PhoneResult.Error.KEY_STORE);
        }
        List<EntryRecord> voided = new ArrayList<>();
        for (EntryRecord e : entries) {
            if (e.status == EntryStatus.PENDING) {
                e.status = EntryStatus.VOIDED;
                voided.add(e);
            }
        }
        entries.add(rec);
        if (active != null) {
            active.entryNo = j;
        }
        if (!commit()) {
            // The key is spent but the entry was never stored or sent. Reload the saved state;
            // the next attempt finds key j used and marks the batch broken.
            return PhoneResult.failed(PhoneResult.Error.STORAGE);
        }
        return PhoneResult.ok(rec);
    }

    /** The stamp's time is server time signed by OffGridTap: the customer phone's sync point. */
    private void syncClock() {
        try {
            clock.synced(FreshnessStamp.decode(stamp).stampedAt());
        } catch (InvalidMessageException e) {
            // Already validated when stored.
        }
    }

    private EntryRecord activePendingEntry() {
        if (active == null || active.entryNo == null) {
            return null;
        }
        EntryRecord e = entries.get(active.entryNo - 1);
        return e.status == EntryStatus.PENDING ? e : null;
    }

    private long[] pendingEntryNumbers() {
        List<Long> out = new ArrayList<>();
        for (EntryRecord e : entries) {
            if (e.status == EntryStatus.PENDING) {
                out.add(e.entry.entryNo());
            }
        }
        long[] arr = new long[out.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = out.get(i);
        }
        return arr;
    }

    private int nextEntryNo() {
        return entries.size() + 1;
    }

    private long lastTotal() {
        return entries == null || entries.isEmpty() ? 0 : entries.get(entries.size() - 1).entry.runningTotal();
    }

    private byte[] prevHash() {
        return entries.isEmpty() ? certEnvelope.hash() : entries.get(entries.size() - 1).envelope.hash();
    }

    private static boolean stampValid(TrustedKeys tk, BatchCertificate bc, Signed s) throws InvalidMessageException {
        FreshnessStamp fs = FreshnessStamp.decode(s);
        ECPublicKey stampKey = tk.keyFor(fs.issuerKeyId(), Purpose.STAMP);
        return stampKey != null && s.isSignedBy(stampKey) && Arrays.equals(fs.batchId(), bc.batchId());
    }

    private static boolean samePublicKeys(List<ECPublicKey> a, List<ECPublicKey> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!Arrays.equals(P256.encodePublicKey(a.get(i)), P256.encodePublicKey(b.get(i)))) {
                return false;
            }
        }
        return true;
    }

    private static PhoneResult.Error errorFor(Status s) {
        switch (s) {
            case NONE:
                return PhoneResult.Error.NO_BATCH;
            case CLOSED:
                return PhoneResult.Error.BATCH_CLOSED;
            case BROKEN:
                return PhoneResult.Error.BATCH_BROKEN;
            default:
                return PhoneResult.Error.BATCH_ALREADY_OPEN;
        }
    }

    private void clear() {
        status = Status.NONE;
        keyAlias = null;
        certEnvelope = null;
        cert = null;
        stamp = null;
        keyList = null;
        trusted = null;
        entries = new ArrayList<>();
        active = null;
    }

    // ---- persistence ----

    private static final long K_VERSION = 0;
    private static final long K_STATUS = 1;
    private static final long K_ALIAS = 2;
    private static final long K_CERT = 3;
    private static final long K_STAMP = 4;
    private static final long K_KEYS = 5;
    private static final long K_KEY_LIST_VERSION = 8;
    private static final long K_ENTRIES = 6;
    private static final long K_ACTIVE = 7;

    /** Saves the in-memory state. On failure, reloads the last saved state and returns false. */
    private boolean commit() {
        try {
            store.save(encode());
            return true;
        } catch (IOException e) {
            try {
                load();
            } catch (IOException reloadFailed) {
                // Keep the in-memory state; the store is unusable and every later commit fails too.
            }
            return false;
        }
    }

    private byte[] encode() {
        Snapshot.Writer w = new Snapshot.Writer().uint(K_VERSION, 2).uint(K_STATUS, status.ordinal())
                .uint(K_KEY_LIST_VERSION, keyListVersion);
        if (status != Status.NONE) {
            w.bytes(K_ALIAS, keyAlias.getBytes(StandardCharsets.UTF_8))
                    .bytes(K_CERT, certEnvelope.encoded())
                    .bytes(K_STAMP, stamp.encoded())
                    .bytes(K_KEYS, keyList.encoded());
            List<CborValue> es = new ArrayList<>();
            for (EntryRecord e : entries) {
                es.add(new Snapshot.Writer()
                        .bytes(0, e.envelope.encoded())
                        .uint(1, e.status.ordinal())
                        .bytes(2, e.acceptance == null ? null : e.acceptance.encoded())
                        .build());
            }
            w.value(K_ENTRIES, Snapshot.array(es));
            if (active != null) {
                Snapshot.Writer a = new Snapshot.Writer().bytes(0, active.tap1);
                if (active.entryNo != null) {
                    a.uint(1, active.entryNo);
                }
                w.value(K_ACTIVE, a.build());
            }
        }
        return w.encode();
    }

    private void load() throws IOException {
        byte[] bytes = store.load();
        clear();
        if (bytes == null) {
            return;
        }
        Snapshot.Reader r = Snapshot.Reader.decode(bytes);
        if (r.uint(K_VERSION) != 2) {
            throw new IOException("unsupported wallet snapshot version");
        }
        keyListVersion = r.uint(K_KEY_LIST_VERSION);
        Status s = Status.values()[(int) r.uint(K_STATUS)];
        if (s == Status.NONE) {
            return;
        }
        try {
            keyAlias = new String(r.bytes(K_ALIAS), StandardCharsets.UTF_8);
            certEnvelope = Signed.decode(r.bytes(K_CERT));
            cert = BatchCertificate.decode(certEnvelope);
            stamp = Signed.decode(r.bytes(K_STAMP));
            keyList = Signed.decode(r.bytes(K_KEYS));
            trusted = KeyList.verify(keyList, root).trustedKeys();
            for (Snapshot.Reader e : r.maps(K_ENTRIES)) {
                Signed env = Signed.decode(e.bytes(0));
                byte[] acc = e.bytesOrNull(2);
                entries.add(new EntryRecord(env, LogEntry.decode(env), EntryStatus.values()[(int) e.uint(1)],
                        acc == null ? null : Signed.decode(acc)));
            }
            if (r.has(K_ACTIVE)) {
                Snapshot.Reader a = r.map(K_ACTIVE);
                byte[] tap1 = a.bytes(0);
                Signed[] parts = PaymentBundle.decodeRequest(tap1);
                active = new Active(tap1, MerchantCredential.decode(parts[0]), PaymentRequest.decode(parts[1]),
                        a.has(1) ? (int) a.uint(1) : null);
            }
        } catch (InvalidMessageException e) {
            throw new IOException("corrupt wallet snapshot", e);
        }
        status = s;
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
