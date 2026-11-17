package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.mockpartner.MockPartnerApplication;
import com.offgridtap.phone.CardService;
import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.KeyListEntry;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.PhoneResult;
import com.offgridtap.phone.Platform;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.FreshnessStamp;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.interfaces.ECPublicKey;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The issuing API end to end: real Postgres (Testcontainers on Colima), the mock bank as a
 * separate app over HTTP, and simulated phones making signed requests. Runs in the sandbox
 * SIMULATOR attestation mode; real attestation is covered by the attestation tests.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IssuingIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    static ConfigurableApplicationContext bankApp;
    static String bankUrl;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws IOException {
        // The bank shares this JVM, so it also sees the platform's application.yml. Command-line
        // arguments outrank that file: the bank gets no Flyway and a harmless datasource.
        bankApp = new SpringApplicationBuilder(MockPartnerApplication.class).run(
                "--server.port=0",
                "--spring.application.name=mock-bank",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.enabled=false");
        bankUrl = "http://localhost:" + bankApp.getEnvironment().getProperty("local.server.port");
        Path keys = Files.createTempDirectory("offgridtap-test").resolve("secrets/issuer-keys.properties");
        r.add("offgridtap.partner-base-url", () -> bankUrl);
        r.add("offgridtap.issuer-keys-file", keys::toString);
    }

    @AfterAll
    static void stopBank() {
        if (bankApp != null) {
            bankApp.close();
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient db;

    private static final long TIER_A_LIMIT = 2_000_000;

    /** A customer with a bank account and an enrolled simulated phone. */
    private final class Phone {
        final String customerId = "cust-" + UUID.randomUUID();
        final HttpPlatform platform = new HttpPlatform("http://localhost:" + port);
        final MockBankClient bank = new MockBankClient(bankUrl);
        final SoftwareKeys keys = new SoftwareKeys();

        Phone(long balance) throws IOException {
            bank.openAccount(customerId, balance);
            platform.enrol(bank.token(customerId));
        }

        List<ECPublicKey> newKeys() throws Exception {
            return keys.create("batch-" + UUID.randomUUID(), 5);
        }
    }

    private static TrustedKeys trusted(List<KeyListEntry> list) throws Exception {
        return KeyListEntry.toTrustedKeys(list);
    }

    @Test
    void enrolledPhoneGetsAHoldBackedModelCBatch() throws Exception {
        Phone phone = new Phone(1_500_000);
        List<ECPublicKey> keys = phone.newKeys();
        Platform.BatchGrant g = phone.platform.requestBatchWithId(new byte[16], 1_000_000, keys);

        TrustedKeys trusted = trusted(g.trustedKeys);
        Signed certEnv = Signed.decode(g.certificate);
        BatchCertificate cert = BatchCertificate.decode(certEnv);
        assertTrue(certEnv.isSignedBy(trusted.keyFor(cert.issuerKeyId(), Purpose.BATCH)), "signed by the batch key");
        assertEquals(BatchCertificate.Model.C, cert.model());
        assertEquals(1_000_000, cert.limit());
        assertArrayEquals(phone.platform.customerRef(), cert.customerRef());
        for (int i = 0; i < keys.size(); i++) {
            assertArrayEquals(P256.encodePublicKey(keys.get(i)), P256.encodePublicKey(cert.keys().get(i)));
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
        List<ECPublicKey> keys = phone.newKeys();
        byte[] requestId = "retry-request-01".getBytes(StandardCharsets.US_ASCII);
        Platform.BatchGrant first = phone.platform.requestBatchWithId(requestId, 1_000_000, keys);
        Platform.BatchGrant again = phone.platform.requestBatchWithId(requestId, 1_000_000, keys);
        assertArrayEquals(first.certificate, again.certificate);
        assertEquals(1_000_000, phone.bank.held(phone.customerId));
    }

    @Test
    void secondBatchWhileOneIsOpenIsRefusedWithoutAnotherHold() throws Exception {
        Phone phone = new Phone(5_000_000);
        phone.platform.requestBatchWithId(new byte[16], 1_000_000, phone.newKeys());
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.requestBatchWithId(randomId(), 1_000_000, phone.newKeys()));
        assertEquals("BATCH_ALREADY_OPEN", e.code);
        assertEquals(1_000_000, phone.bank.held(phone.customerId));
    }

    @Test
    void limitIsCappedByTierAndByBalance() throws Exception {
        Phone rich = new Phone(10_000_000);
        Platform.BatchGrant g = rich.platform.requestBatchWithId(randomId(), 9_000_000, rich.newKeys());
        assertEquals(TIER_A_LIMIT, BatchCertificate.decode(Signed.decode(g.certificate)).limit(), "capped at Tier A limit");

        Phone poor = new Phone(300_000);
        Platform.BatchGrant h = poor.platform.requestBatchWithId(randomId(), 1_000_000, poor.newKeys());
        assertEquals(300_000, BatchCertificate.decode(Signed.decode(h.certificate)).limit(), "whole balance held");
    }

    @Test
    void noBalanceMeansNoHoldAndNoBatch() throws Exception {
        Phone phone = new Phone(0);
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.requestBatchWithId(randomId(), 1_000_000, phone.newKeys()));
        assertEquals("PARTNER_REFUSED", e.code);
        assertEquals(0L, openBatches(phone.platform.customerRef()));
    }

    // If the bank is down there is no hold, so there must be no certificate; once it's back the
    // same request ID succeeds.
    @Test
    void partnerOutageIssuesNothingAndTheRetryWorks() throws Exception {
        Phone phone = new Phone(1_500_000);
        List<ECPublicKey> keys = phone.newKeys();
        byte[] requestId = randomId();
        phone.bank.outage(true);
        try {
            HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                    () -> phone.platform.requestBatchWithId(requestId, 1_000_000, keys));
            assertEquals("PARTNER_UNAVAILABLE", e.code);
        } finally {
            phone.bank.outage(false);
        }
        assertEquals(0L, openBatches(phone.platform.customerRef()));
        assertNotNull(phone.platform.requestBatchWithId(requestId, 1_000_000, keys).certificate);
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
        HttpPlatform platform = new HttpPlatform("http://localhost:" + port);
        assertEquals("PARTNER_REFUSED", assertThrows(HttpPlatform.PlatformError.class,
                () -> platform.enrol("tok_forged")).code);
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
        Platform.BatchGrant g = phone.platform.requestBatchWithId(randomId(), 1_000_000, phone.newKeys());
        BatchCertificate cert = BatchCertificate.decode(Signed.decode(g.certificate));
        FreshnessStamp s = FreshnessStamp.decode(Signed.decode(phone.platform.refreshStamp(cert.batchId())));
        assertArrayEquals(cert.batchId(), s.batchId());

        phone.bank.releaseHold(new String(cert.holdRef(), StandardCharsets.US_ASCII), 100_000);
        assertEquals("HOLD_NOT_ACTIVE", assertThrows(HttpPlatform.PlatformError.class,
                () -> phone.platform.refreshStamp(cert.batchId())).code);
    }

    @Test
    void sandboxIssuesMerchantCredentialsSignedByTheMerchantKey() throws Exception {
        HttpPlatform platform = new HttpPlatform("http://localhost:" + port);
        SoftwareSigner pos = new SoftwareSigner();
        Signed env = Signed.decode(platform.provisionMerchant(randomId(), randomId(), pos.publicKey(), "Mama Put"));
        MerchantCredential c = MerchantCredential.decode(env);
        TrustedKeys trusted = trusted(platform.merchantSync(new byte[16], new byte[16]).trustedKeys);
        assertTrue(env.isSignedBy(trusted.keyFor(c.issuerKeyId(), Purpose.MERCHANT)));
    }

    // Phase 2's goal: a simulator phone gets a real, hold-backed batch from the running platform,
    // a simulator merchant trusts the platform's real keys, and an offline payment is accepted.
    @Test
    void phoneWithAPlatformBatchPaysAMerchantOffline() throws Exception {
        String customerId = "cust-" + UUID.randomUUID();
        MockBankClient bank = new MockBankClient(bankUrl);
        bank.openAccount(customerId, 1_500_000);
        HttpPlatform platform = new HttpPlatform("http://localhost:" + port);
        platform.enrol(bank.token(customerId));

        World world = new World(java.time.Instant.now().getEpochSecond());
        CustomerWallet wallet = CustomerWallet.open(new Stores.Memory(), new SoftwareKeys(), world.clock());
        PhoneResult<BatchCertificate> refill = wallet.refill(platform, platform.customerRef(), 1_000_000, 5);
        assertTrue(refill.isOk(), "refill from the platform: " + refill);
        assertEquals(1_000_000, bank.held(customerId), "the bank holds the offline money");

        SoftwareSigner pos = new SoftwareSigner();
        MerchantTerminal terminal = MerchantTerminal.open(new Stores.Memory(), pos, world.clock());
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

    private long openBatches(byte[] customerRef) {
        return db.sql("SELECT count(*) FROM batches WHERE customer_ref = ? AND status = 'OPEN'")
                .param(customerRef).query(Long.class).single();
    }

    private static byte[] randomId() {
        UUID u = UUID.randomUUID();
        byte[] b = new byte[16];
        for (int i = 0; i < 8; i++) {
            b[i] = (byte) (u.getMostSignificantBits() >>> (8 * (7 - i)));
            b[8 + i] = (byte) (u.getLeastSignificantBits() >>> (8 * (7 - i)));
        }
        return b;
    }
}
