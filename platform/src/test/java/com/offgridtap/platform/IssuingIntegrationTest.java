package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CardService;
import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.PhoneResult;
import com.offgridtap.phone.Platform;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.simulator.HttpPlatform;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.NfcLink;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.SoftwareSigner;
import com.offgridtap.simulator.Stores;
import com.offgridtap.simulator.World;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The issuing API end to end: real Postgres (Testcontainers on Colima), the mock bank as a
 * separate app over HTTP, and simulated phones making signed requests. Runs in the sandbox
 * SIMULATOR attestation mode; real attestation is covered by the attestation tests.
 */
class IssuingIntegrationTest extends PlatformTestSupport {

    private static final long TIER_A_LIMIT = 2_000_000;

    /** A customer with a bank account and an enrolled simulated phone. */
    private final class Phone {
        final String customerId = "cust-" + UUID.randomUUID();
        final HttpPlatform platform = new HttpPlatform(platformUrl());
        final MockBankClient bank = new MockBankClient(bankUrl);
        final SoftwareKeys keys = new SoftwareKeys();

        Phone(long balance) throws IOException {
            bank.openAccount(customerId, balance);
            platform.enrol(bank.token(customerId));
        }

        List<SingleUseKeys.CreatedKey> lastKeys;

        /** The real-phone order: get a challenge, create keys attested with it, then request. */
        Platform.BatchGrant batch(byte[] requestId, long amount) throws Exception {
            byte[] challenge = platform.challenge();
            lastKeys = keys.create("batch-" + UUID.randomUUID(), 5, challenge);
            return platform.requestBatchWithId(requestId, challenge, amount, lastKeys);
        }
    }

    /** The phone's view: OffGridTap keys only from a key list signed by the root it ships with. */
    private TrustedKeys trusted(byte[] signedKeyList) throws Exception {
        return KeyList.verify(Signed.decode(signedKeyList), keyList.root()).trustedKeys();
    }

    @Test
    void enrolledPhoneGetsAHoldBackedModelCBatch() throws Exception {
        Phone phone = new Phone(1_500_000);
        Platform.BatchGrant g = phone.batch(new byte[16], 1_000_000);
        List<SingleUseKeys.CreatedKey> keys = phone.lastKeys;

        TrustedKeys trusted = trusted(g.keyList);
        Signed certEnv = Signed.decode(g.certificate);
        BatchCertificate cert = BatchCertificate.decode(certEnv);
        assertTrue(certEnv.isSignedBy(trusted.keyFor(cert.issuerKeyId(), Purpose.BATCH)), "signed by the batch key");
        assertEquals(BatchCertificate.Model.C, cert.model());
        assertEquals(1_000_000, cert.limit());
        assertArrayEquals(phone.platform.customerRef(), cert.customerRef());
        for (int i = 0; i < keys.size(); i++) {
            assertArrayEquals(P256.encodePublicKey(keys.get(i).publicKey), P256.encodePublicKey(cert.keys().get(i)));
        }
        Signed stampEnv = Signed.decode(g.stamp);
        FreshnessStamp stamp = FreshnessStamp.decode(stampEnv);
        assertArrayEquals(cert.batchId(), stamp.batchId());
        assertTrue(stampEnv.isSignedBy(trusted.keyFor(stamp.issuerKeyId(), Purpose.STAMP)), "signed by the stamp key");
        assertEquals(1_000_000, phone.bank.held(phone.customerId), "bank holds exactly L");
    }

    // A network retry must never place a second hold or issue a second batch.
    @Test
    void retryWithSameRequestIdReturnsTheSameBatchAndOneHold() throws Exception {
        Phone phone = new Phone(1_500_000);
        byte[] requestId = "retry-request-01".getBytes(StandardCharsets.US_ASCII);
        Platform.BatchGrant first = phone.batch(requestId, 1_000_000);
        Platform.BatchGrant again = phone.batch(requestId, 1_000_000);
        assertArrayEquals(first.certificate, again.certificate);
        assertEquals(1_000_000, phone.bank.held(phone.customerId));
    }

    @Test
    void secondBatchWhileOneIsOpenIsRefusedWithoutAnotherHold() throws Exception {
        Phone phone = new Phone(5_000_000);
        phone.batch(new byte[16], 1_000_000);
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.batch(randomId(), 1_000_000));
        assertEquals("BATCH_ALREADY_OPEN", e.code);
        assertEquals(1_000_000, phone.bank.held(phone.customerId));
    }

    @Test
    void limitIsCappedByTierAndByBalance() throws Exception {
        Phone rich = new Phone(10_000_000);
        Platform.BatchGrant g = rich.batch(randomId(), 9_000_000);
        assertEquals(TIER_A_LIMIT, BatchCertificate.decode(Signed.decode(g.certificate)).limit(), "capped at Tier A limit");

        Phone poor = new Phone(300_000);
        Platform.BatchGrant h = poor.batch(randomId(), 1_000_000);
        assertEquals(300_000, BatchCertificate.decode(Signed.decode(h.certificate)).limit(), "whole balance held");
    }

    @Test
    void noBalanceMeansNoHoldAndNoBatch() throws Exception {
        Phone phone = new Phone(0);
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.batch(randomId(), 1_000_000));
        assertEquals("PARTNER_REFUSED", e.code);
        assertEquals(0L, openBatches(phone.platform.customerRef()));
    }

    // If the bank is down there is no hold, so there must be no certificate; once it's back the
    // same request ID succeeds.
    @Test
    void partnerOutageIssuesNothingAndTheRetryWorks() throws Exception {
        Phone phone = new Phone(1_500_000);
        byte[] requestId = randomId();
        phone.bank.outage(true);
        try {
            HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                    () -> phone.batch(requestId, 1_000_000));
            assertEquals("PARTNER_UNAVAILABLE", e.code);
        } finally {
            phone.bank.outage(false);
        }
        assertEquals(0L, openBatches(phone.platform.customerRef()));
        assertNotNull(phone.batch(requestId, 1_000_000).certificate);
    }

    // A captured request can't be sent again.
    @Test
    void replayedNonceIsRefused() throws Exception {
        Phone phone = new Phone(1_500_000);
        byte[] nonce = phone.platform.call("/v1/challenge", new byte[0]).get(0) instanceof CborValue.Bytes b
                ? b.value() : null;
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(new byte[16]));
        byte[] request = phone.platform.signedRequest(phone.platform.deviceId(), nonce, DeviceRequest.REFRESH_STAMP, p);
        HttpPlatform.PlatformError first = assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.call("/v1/batches/stamp", request));
        assertEquals("NO_SUCH_BATCH", first.code, "first use passes the nonce check");
        HttpPlatform.PlatformError replay = assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.call("/v1/batches/stamp", request));
        assertEquals("NONCE_INVALID", replay.code);
    }

    @Test
    void requestFromAnotherKeyOrUnknownDeviceIsRefused() throws Exception {
        Phone victim = new Phone(1_500_000);
        Phone attacker = new Phone(1_500_000);
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(new byte[16]));
        byte[] forged = attacker.platform.signedRequest(victim.platform.deviceId(), DeviceRequest.REFRESH_STAMP, p);
        assertEquals("BAD_SIGNATURE", assertThrows(HttpPlatform.PlatformError.class,
                () -> attacker.platform.call("/v1/batches/stamp", forged)).code);
        byte[] unknown = attacker.platform.signedRequest(randomId(), DeviceRequest.REFRESH_STAMP, p);
        assertEquals("UNKNOWN_DEVICE", assertThrows(HttpPlatform.PlatformError.class,
                () -> attacker.platform.call("/v1/batches/stamp", unknown)).code);
    }

    // The endpoint is signed, so a request can't be redirected to another endpoint.
    @Test
    void requestSentToTheWrongEndpointIsRefused() throws Exception {
        Phone phone = new Phone(1_500_000);
        TreeMap<Long, CborValue> p = new TreeMap<>();
        p.put(0L, new CborValue.Bytes(new byte[16]));
        byte[] stampRequest = phone.platform.signedRequest(phone.platform.deviceId(), DeviceRequest.REFRESH_STAMP, p);
        assertEquals("WRONG_ENDPOINT", assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.call("/v1/batches", stampRequest)).code);
    }

    @Test
    void unknownPartnerTokenCannotEnrol() {
        HttpPlatform platform = new HttpPlatform(platformUrl());
        assertEquals("PARTNER_REFUSED", assertThrows(HttpPlatform.PlatformError.class,
                () -> platform.enrol("tok_forged")).code);
    }

    // A stolen partner token lets an attacker enrol their own genuine device; the per-customer cap
    // bounds how many devices one customer can accumulate. (EnrolmentService.MAX_DEVICES_PER_CUSTOMER)
    @Test
    void enrolmentIsCappedPerCustomer() throws Exception {
        String customerId = "cust-" + UUID.randomUUID();
        MockBankClient bank = new MockBankClient(bankUrl);
        bank.openAccount(customerId, 1_500_000);
        for (int i = 0; i < 5; i++) {
            new HttpPlatform(platformUrl()).enrol(bank.token(customerId));
        }
        HttpPlatform sixth = new HttpPlatform(platformUrl());
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> sixth.enrol(bank.token(customerId)));
        assertEquals(403, e.status);
        assertEquals("DEVICE_LIMIT", e.code);
    }

    // Devices enrolled without the real checks must be findable once the real checks arrive.
    @Test
    void enrolmentRecordsWhereEachVerdictCameFrom() throws Exception {
        Phone phone = new Phone(1_000);
        Map<String, Object> row = db.sql("SELECT attestation_source, integrity_source FROM devices WHERE device_id = ?")
                .param(phone.platform.deviceId()).query().singleRow();
        assertEquals("SIMULATOR", row.get("attestation_source"));
        assertEquals("STUB", row.get("integrity_source"));
    }

    @Test
    void stampRefreshWorksWhileTheHoldIsIntactAndStopsWhenItIsNot() throws Exception {
        Phone phone = new Phone(1_500_000);
        Platform.BatchGrant g = phone.batch(randomId(), 1_000_000);
        BatchCertificate cert = BatchCertificate.decode(Signed.decode(g.certificate));
        FreshnessStamp s = FreshnessStamp.decode(Signed.decode(phone.platform.refreshStamp(cert.batchId())));
        assertArrayEquals(cert.batchId(), s.batchId());

        phone.bank.releaseHold(new String(cert.holdRef(), StandardCharsets.US_ASCII), 100_000);
        assertEquals("HOLD_NOT_ACTIVE", assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.refreshStamp(cert.batchId())).code);
    }

    @Test
    void sandboxIssuesMerchantCredentialsSignedByTheMerchantKey() throws Exception {
        HttpPlatform platform = new HttpPlatform(platformUrl());
        SoftwareSigner pos = new SoftwareSigner();
        Signed env = Signed.decode(platform.provisionMerchant(randomId(), randomId(), pos.publicKey(), "Mama Put"));
        MerchantCredential c = MerchantCredential.decode(env);
        TrustedKeys trusted = trusted(keyList.envelope());
        assertTrue(env.isSignedBy(trusted.keyFor(c.issuerKeyId(), Purpose.MERCHANT)));
    }

    // Phase 2's goal: a simulator phone gets a real, hold-backed batch from the running platform,
    // a simulator merchant trusts the platform's real keys, and an offline payment is accepted.
    @Test
    void phoneWithAPlatformBatchPaysAMerchantOffline() throws Exception {
        String customerId = "cust-" + UUID.randomUUID();
        MockBankClient bank = new MockBankClient(bankUrl);
        bank.openAccount(customerId, 1_500_000);
        HttpPlatform platform = new HttpPlatform(platformUrl());
        platform.enrol(bank.token(customerId));

        World world = new World(java.time.Instant.now().getEpochSecond());
        CustomerWallet wallet = CustomerWallet.open(new Stores.Memory(), new SoftwareKeys(), world.clock(),
                keyList.root());
        PhoneResult<BatchCertificate> refill = wallet.refill(platform, 1_000_000, 5);
        assertTrue(refill.isOk(), "refill from the platform: " + refill);
        assertEquals(1_000_000, bank.held(customerId), "the bank holds the offline money");

        SoftwareSigner pos = new SoftwareSigner();
        MerchantTerminal terminal = MerchantTerminal.open(new Stores.Memory(), pos, world.clock(), keyList.root());
        terminal.provision(platform.provisionMerchant(randomId(), randomId(), pos.publicKey(), "Mama Put"));
        assertTrue(terminal.sync(platform).isOk(), "merchant syncs the platform's keys");

        CardService card = new CardService(wallet);
        ReaderSession reader = new ReaderSession(terminal);
        byte[] request = terminal.newRequest(400_000).value();
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED, reader.tap1(NfcLink.clean(card), request));
        assertTrue(wallet.approve().isOk());
        ReaderSession.Tap2Result paid = reader.tap2(NfcLink.clean(card));
        assertEquals(ReaderSession.Tap2Outcome.PAID, paid.outcome, paid.toString());
        assertEquals(600_000, wallet.room());

        assertTrue(wallet.refreshStamp(platform).isOk(), "stamp refresh from the platform");
    }

    // Expired nonces can never be used again, so cleanup removes them and only them.
    @Test
    void cleanupDeletesExpiredNoncesOnly() throws Exception {
        byte[] expired = randomId();
        db.sql("INSERT INTO nonces (nonce, expires_at) VALUES (?, now() - interval '1 minute')").param(expired).update();
        byte[] fresh = nonces.issue();
        assertTrue(nonces.deleteExpired() >= 1);
        assertEquals(0L, db.sql("SELECT count(*) FROM nonces WHERE nonce = ?").param(expired).query(Long.class).single());
        assertEquals(1L, db.sql("SELECT count(*) FROM nonces WHERE nonce = ?").param(fresh).query(Long.class).single());
        assertTrue(nonces.consume(fresh), "an unexpired nonce still works after cleanup");
    }

    private long openBatches(byte[] customerRef) {
        return db.sql("SELECT count(*) FROM batches WHERE customer_ref = ? AND status = 'OPEN'")
                .param(customerRef).query(Long.class).single();
    }
}
