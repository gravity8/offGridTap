package com.offgridtap.platform.issuing;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.Nonces;
import com.offgridtap.platform.keys.IssuerKeys;
import com.offgridtap.platform.keys.SignedKeyList;
import com.offgridtap.platform.merchants.AdminService;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.MerchantCredential;
import java.security.InvalidKeyException;
import java.time.Clock;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Phase 2 HTTP API (docs/api.md). Bodies are CBOR. */
@RestController
@RequestMapping(path = "/v1", produces = IssuingController.CBOR)
public class IssuingController {

    public static final String CBOR = "application/cbor";

    private final Nonces nonces;
    private final EnrolmentService enrolment;
    private final BatchService batches;
    private final IssuerKeys issuer;
    private final Clock clock;
    private final SignedKeyList keyList;
    private final AdminService admin;

    public IssuingController(Nonces nonces, EnrolmentService enrolment, BatchService batches, IssuerKeys issuer,
            Clock clock, SignedKeyList keyList, AdminService admin) {
        this.nonces = nonces;
        this.enrolment = enrolment;
        this.batches = batches;
        this.issuer = issuer;
        this.clock = clock;
        this.keyList = keyList;
        this.admin = admin;
    }

    @PostMapping("/challenge")
    public byte[] challenge() {
        return CborMaps.builder().bytes(0, nonces.issue()).uint(1, clock.instant().getEpochSecond()).encode();
    }

    /** The trusted-key list, signed by the root. Phones verify it against the root they ship with. */
    @GetMapping("/keys")
    public byte[] keys() {
        return CborMaps.builder()
                .uint(0, clock.instant().getEpochSecond())
                .bytes(1, keyList.envelope())
                .encode();
    }

    /**
     * Sandbox only, for dev tools: the root public key. Real apps ship it in their build; asking
     * the network for it would let whoever answers choose what the phone trusts.
     */
    @GetMapping("/keys/root")
    public byte[] rootKey() {
        if (issuer.environment() != IssuerKeys.Environment.SANDBOX) {
            throw ApiException.notFound("NOT_AVAILABLE");
        }
        return CborMaps.builder()
                .bytes(0, keyList.root().keyId())
                .bytes(1, P256.encodePublicKey(keyList.root().key()))
                .encode();
    }

    @PostMapping(path = "/devices", consumes = CBOR)
    public byte[] enrol(@RequestBody byte[] body) {
        return enrolment.enrol(body);
    }

    @PostMapping(path = "/batches", consumes = CBOR)
    public byte[] requestBatch(@RequestBody byte[] body) {
        return batches.requestBatch(body);
    }

    @PostMapping(path = "/batches/stamp", consumes = CBOR)
    public byte[] refreshStamp(@RequestBody byte[] body) {
        return batches.refreshStamp(body);
    }

    /** Sandbox only: issue a merchant credential so simulator merchants trust the real keys. */
    @PostMapping(path = "/admin/merchants", consumes = CBOR)
    public byte[] merchant(@RequestBody byte[] body) {
        if (issuer.environment() != IssuerKeys.Environment.SANDBOX) {
            throw ApiException.notFound("NOT_AVAILABLE");
        }
        CborValue.Map m = CborMaps.decode(body);
        long now = clock.instant().getEpochSecond();
        byte[] merchantRef = CborMaps.bytes(m, 0, 16, 16);
        byte[] posId = CborMaps.bytes(m, 1, 16, 16);
        byte[] posKey = CborMaps.bytes(m, 2, 65, 65);
        byte[] account = CborMaps.bytesOrNull(m, 4, 1, 64);
        try {
            byte[] credential = issuer.sign(Purpose.MERCHANT, MerchantCredential.body(merchantRef, posId,
                    P256.decodePublicKey(posKey), CborMaps.bytes(m, 3, 1, 64),
                    now, now + MerchantCredential.MAX_LIFETIME_SECONDS, issuer.keyId(Purpose.MERCHANT))).encoded();
            // Register the POS key: acceptances count only if signed by a registered key, and
            // payouts go to this registered account, never one named in an upload or a sync.
            admin.registerMerchant(merchantRef, posId, posKey, account == null
                    ? "sandbox-" + java.util.HexFormat.of().formatHex(merchantRef)
                    : new String(account, java.nio.charset.StandardCharsets.UTF_8), CborMaps.bytes(m, 3, 1, 64));
            return CborMaps.builder().bytes(0, credential).encode();
        } catch (InvalidKeyException e) {
            throw ApiException.badRequest("MALFORMED");
        }
    }
}
