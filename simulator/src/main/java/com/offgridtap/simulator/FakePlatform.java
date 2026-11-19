package com.offgridtap.simulator;

import com.offgridtap.phone.Platform;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.MerchantSync;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.Signed;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-process stand-in for the OffGridTap platform plus one partner (bank/wallet) that places,
 * captures and releases holds. Enough to run the Model C flow end to end.
 *
 * <p><b>Not the real settlement logic.</b> Claim handling here only checks signatures, dedupes
 * by (batch, entry number) and flags conflicting bodies, so the simulator can show money moving.
 * Phase 3 builds the real claims engine (full log re-verification, voided-entry rules, claim
 * window, reserve) and replaces this class.
 */
public final class FakePlatform implements Platform {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long WEEK = 7L * 24 * 60 * 60;
    private static final long CREDENTIAL_LIFETIME = MerchantCredential.MAX_LIFETIME_SECONDS;

    private final World world;
    private final SoftwareSigner batchKey = new SoftwareSigner();
    private final SoftwareSigner stampKey = new SoftwareSigner();
    private final SoftwareSigner merchantKey = new SoftwareSigner();
    private final byte[] batchKeyId = {1, 1, 1, 1, 1, 1, 1, 1};
    private final byte[] stampKeyId = {2, 2, 2, 2, 2, 2, 2, 2};
    private final byte[] merchantKeyId = {3, 3, 3, 3, 3, 3, 3, 3};
    private final SoftwareSigner syncKey = new SoftwareSigner();
    private final byte[] syncKeyId = {4, 4, 4, 4, 4, 4, 4, 4};
    private final SoftwareSigner rootKey = new SoftwareSigner();
    private final byte[] rootKeyId = {0x0f, 0x0f, 0x0f, 0x0f, 0x0f, 0x0f, 0x0f, 0x0f};
    private byte[] keyList;
    private final Set<String> challenges = new HashSet<>();
    private final Map<String, Long> syncSeqs = new HashMap<>();
    private final Map<String, String> merchantNames = new HashMap<>();

    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, Batch> batches = new HashMap<>();
    private final Map<String, byte[]> claimed = new HashMap<>();
    private final Map<String, ECPublicKey> posKeys = new HashMap<>();
    private final Map<String, Long> merchantPaid = new HashMap<>();
    private final List<String> conflicts = new ArrayList<>();
    private final List<byte[]> blocked = new ArrayList<>();
    private long merchantOfflineLimit = 5_000_000;
    private boolean online = true;
    private int duplicateClaims;

    private static final class Account {
        long balance;
        long held;
    }

    private static final class Batch {
        final String customer;
        final long limit;
        long captured;
        boolean closed;

        Batch(String customer, long limit) {
            this.customer = customer;
            this.limit = limit;
        }
    }

    public FakePlatform(World world) {
        this.world = world;
        publishKeyList(1);
    }

    /** Signs and serves a key list with this version (tests use a lower one to try a rollback). */
    public synchronized void publishKeyList(long version, Purpose... revoked) {
        List<Purpose> r = Arrays.asList(revoked);
        List<KeyList.Entry> keys = Arrays.asList(
                new KeyList.Entry(batchKeyId, P256.encodePublicKey(batchKey.publicKey()), Purpose.BATCH,
                        r.contains(Purpose.BATCH)),
                new KeyList.Entry(stampKeyId, P256.encodePublicKey(stampKey.publicKey()), Purpose.STAMP,
                        r.contains(Purpose.STAMP)),
                new KeyList.Entry(merchantKeyId, P256.encodePublicKey(merchantKey.publicKey()), Purpose.MERCHANT,
                        r.contains(Purpose.MERCHANT)),
                new KeyList.Entry(syncKeyId, P256.encodePublicKey(syncKey.publicKey()), Purpose.SYNC,
                        r.contains(Purpose.SYNC)));
        keyList = sign(rootKey, KeyList.body(version, world.now(), keys, rootKeyId)).encoded();
    }

    /** Test hook: the next sync answers reuse old sequence numbers, as a rollback would. */
    public synchronized void rewindSyncSequences() {
        syncSeqs.clear();
    }

    /** The root key the simulated phones ship with. */
    public RootKey root() {
        return new RootKey(rootKeyId, rootKey.publicKey());
    }

    // ---- setup and inspection (not part of the Platform interface) ----

    public synchronized void openAccount(byte[] customerRef, long balance) {
        account(customerRef).balance = balance;
    }

    /** Onboards a merchant POS and returns its credential. */
    public synchronized byte[] provisionMerchant(byte[] merchantRef, byte[] posId, ECPublicKey posKey, String name) {
        posKeys.put(hex(merchantRef) + hex(posId), posKey);
        merchantNames.put(hex(merchantRef) + hex(posId), name);
        return credential(merchantRef, posId, posKey, name);
    }

    private byte[] credential(byte[] merchantRef, byte[] posId, ECPublicKey posKey, String name) {
        long now = world.now();
        return sign(merchantKey, MerchantCredential.body(merchantRef, posId, posKey,
                name.getBytes(StandardCharsets.UTF_8), now, now + CREDENTIAL_LIFETIME, merchantKeyId)).encoded();
    }

    public synchronized void setOnline(boolean online) {
        this.online = online;
    }

    public synchronized long balance(byte[] customerRef) {
        return account(customerRef).balance;
    }

    public synchronized long held(byte[] customerRef) {
        return account(customerRef).held;
    }

    public synchronized long available(byte[] customerRef) {
        Account a = account(customerRef);
        return a.balance - a.held;
    }

    public synchronized long merchantPaid(byte[] merchantRef) {
        Long v = merchantPaid.get(hex(merchantRef));
        return v == null ? 0 : v;
    }

    public synchronized int claimCount() {
        return claimed.size();
    }

    public synchronized int duplicateClaims() {
        return duplicateClaims;
    }

    public synchronized List<String> conflicts() {
        return new ArrayList<>(conflicts);
    }

    /**
     * The platform as one customer's enrolled phone sees it: the real platform knows the customer
     * from the device, so batch requests carry no customer reference.
     */
    public Platform forCustomer(byte[] customerRef) {
        byte[] ref = customerRef.clone();
        FakePlatform outer = this;
        return new Platform() {
            @Override
            public byte[] challenge() throws IOException {
                return outer.challenge();
            }

            @Override
            public BatchGrant requestBatch(byte[] challenge, long amount, List<SingleUseKeys.CreatedKey> keys)
                    throws IOException {
                List<ECPublicKey> pubs = new ArrayList<>();
                for (SingleUseKeys.CreatedKey k : keys) {
                    pubs.add(k.publicKey);
                }
                return outer.issueBatch(ref, amount, pubs);
            }

            @Override
            public byte[] refreshStamp(byte[] batchId) throws IOException {
                return outer.refreshStamp(batchId);
            }

            @Override
            public void uploadLog(byte[] bundle, List<byte[]> acceptances) throws IOException {
                outer.uploadLog(bundle, acceptances);
            }

            @Override
            public byte[] merchantSync(byte[] signedRequest) throws IOException {
                return outer.merchantSync(signedRequest);
            }

            @Override
            public void uploadClaims(List<Claim> claims) throws IOException {
                outer.uploadClaims(claims);
            }
        };
    }

    // ---- Platform ----

    /** The fake doesn't check challenges: simulator keys have no attestation. */
    @Override
    public synchronized byte[] challenge() throws IOException {
        requireOnline();
        byte[] c = random(16);
        challenges.add(hex(c));
        return c;
    }

    /** Batches are requested through {@link #forCustomer}, which knows whose phone is asking. */
    @Override
    public BatchGrant requestBatch(byte[] challenge, long amount, List<SingleUseKeys.CreatedKey> keys)
            throws IOException {
        throw new IOException("not enrolled: use forCustomer(customerRef)");
    }

    private synchronized BatchGrant issueBatch(byte[] customerRef, long amount, List<ECPublicKey> keys)
            throws IOException {
        requireOnline();
        Account a = account(customerRef);
        // Model C: if the balance is below the chosen amount, the whole available balance is held.
        long limit = Math.min(amount, a.balance - a.held);
        if (limit <= 0) {
            throw new IOException("partner refused the hold: no available balance");
        }
        a.held += limit;
        byte[] batchId = random(16);
        long now = world.now();
        Signed cert = sign(batchKey, BatchCertificate.modelCBody(batchId, customerRef, BatchCertificate.Tier.A, limit,
                keys, now, now + WEEK, batchKeyId, ("HOLD-" + hex(batchId).substring(0, 8)).getBytes(StandardCharsets.US_ASCII)));
        batches.put(hex(batchId), new Batch(hex(customerRef), limit));
        return new BatchGrant(cert.encoded(), stamp(batchId), keyList);
    }

    @Override
    public synchronized byte[] refreshStamp(byte[] batchId) throws IOException {
        requireOnline();
        Batch b = batches.get(hex(batchId));
        if (b == null || b.closed) {
            throw new IOException("no open batch");
        }
        return stamp(batchId);
    }

    @Override
    public synchronized void uploadLog(byte[] bundleBytes, List<byte[]> acceptances) throws IOException {
        requireOnline();
        try {
            PaymentBundle bundle = PaymentBundle.decode(bundleBytes);
            BatchCertificate cert = BatchCertificate.decode(bundle.certificate());
            if (!bundle.certificate().isSignedBy(batchKey.publicKey())) {
                throw new IOException("certificate not ours");
            }
            List<LogEntry> entries = new ArrayList<>();
            for (Signed s : bundle.entries()) {
                LogEntry e = LogEntry.decode(s);
                if (!s.isSignedBy(cert.keys().get((int) e.entryNo() - 1))) {
                    throw new IOException("entry " + e.entryNo() + " not signed by its key");
                }
                entries.add(e);
            }
            for (byte[] a : acceptances) {
                AcceptanceRecord acc = AcceptanceRecord.decode(Signed.decode(a));
                LogEntry e = entries.get((int) acc.entryNo() - 1);
                if (acceptanceValid(acc, e)) {
                    claim(cert, e, acc.merchantRef());
                }
            }
            LogEntry last = entries.get(entries.size() - 1);
            Batch b = batches.get(hex(cert.batchId()));
            if (last.kind() == LogEntry.Kind.CLOSE && b != null && !b.closed) {
                // Release the free room at once; entries not yet claimed stay held.
                b.closed = true;
                account(cert.customerRef()).held -= b.limit - last.runningTotal();
            }
        } catch (InvalidMessageException | IndexOutOfBoundsException e) {
            throw new IOException("bad upload", e);
        }
    }

    @Override
    public synchronized byte[] merchantSync(byte[] signedRequest) throws IOException {
        requireOnline();
        try {
            Signed env = Signed.decode(signedRequest);
            DeviceRequest r = DeviceRequest.decode(env);
            CborValue merchantValue = r.payload().get(0);
            if (r.endpoint() != DeviceRequest.MERCHANT_SYNC || !(merchantValue instanceof CborValue.Bytes)) {
                throw new IOException("bad sync request");
            }
            byte[] merchantRef = ((CborValue.Bytes) merchantValue).value();
            String pos = hex(merchantRef) + hex(r.deviceId());
            ECPublicKey posKey = posKeys.get(pos);
            if (posKey == null || !env.isSignedBy(posKey) || !challenges.remove(hex(r.nonce()))) {
                throw new IOException("sync request refused");
            }
            long seq = syncSeqs.merge(pos, 1L, Long::sum);
            return sign(syncKey, MerchantSync.body(merchantRef, r.deviceId(), r.nonce(), seq, world.now(),
                    merchantOfflineLimit, new ArrayList<byte[]>(), new ArrayList<>(blocked), keyList,
                    credential(merchantRef, r.deviceId(), posKey, merchantNames.get(pos)), syncKeyId)).encoded();
        } catch (InvalidMessageException e) {
            throw new IOException("bad sync request", e);
        }
    }

    @Override
    public synchronized void uploadClaims(List<Claim> claims) throws IOException {
        requireOnline();
        try {
            for (Claim c : claims) {
                PaymentBundle bundle = PaymentBundle.decode(c.bundle);
                BatchCertificate cert = BatchCertificate.decode(bundle.certificate());
                if (!bundle.certificate().isSignedBy(batchKey.publicKey())) {
                    continue;
                }
                AcceptanceRecord acc = AcceptanceRecord.decode(Signed.decode(c.acceptance));
                Signed entryEnv = bundle.entries().get((int) acc.entryNo() - 1);
                LogEntry e = LogEntry.decode(entryEnv);
                if (entryEnv.isSignedBy(cert.keys().get((int) e.entryNo() - 1)) && acceptanceValid(acc, e)) {
                    claim(cert, e, acc.merchantRef());
                }
            }
        } catch (InvalidMessageException | IndexOutOfBoundsException e) {
            throw new IOException("bad claim upload", e);
        }
    }

    // ---- internals ----

    private boolean acceptanceValid(AcceptanceRecord acc, LogEntry e) {
        ECPublicKey pos = posKeys.get(hex(acc.merchantRef()) + hex(acc.posId()));
        return pos != null && acc.envelope().isSignedBy(pos)
                && Arrays.equals(acc.entryHash(), e.envelope().hash())
                && Arrays.equals(acc.merchantRef(), e.merchantRef());
    }

    /** Pays once per (batch, entry number); a different body at a used position is a conflict. */
    private void claim(BatchCertificate cert, LogEntry e, byte[] merchantRef) {
        String key = hex(cert.batchId()) + ":" + e.entryNo();
        byte[] body = e.envelope().body();
        byte[] previous = claimed.get(key);
        if (previous != null) {
            if (Arrays.equals(previous, body)) {
                duplicateClaims++;
            } else {
                conflicts.add(key);
            }
            return;
        }
        claimed.put(key, body);
        Batch b = batches.get(hex(cert.batchId()));
        Account a = account(cert.customerRef());
        a.balance -= e.amount();
        a.held -= e.amount();
        b.captured += e.amount();
        merchantPaid.merge(hex(merchantRef), e.amount(), Long::sum);
    }

    private byte[] stamp(byte[] batchId) {
        return sign(stampKey, FreshnessStamp.body(batchId, world.now(), stampKeyId)).encoded();
    }

    private Account account(byte[] customerRef) {
        return accounts.computeIfAbsent(hex(customerRef), k -> new Account());
    }

    private void requireOnline() throws IOException {
        if (!online) {
            throw new IOException("offline");
        }
    }

    private static Signed sign(SoftwareSigner key, byte[] body) {
        try {
            return Signed.of(body, key.sign(body));
        } catch (GeneralSecurityException | InvalidMessageException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x & 0xff));
        }
        return sb.toString();
    }
}
