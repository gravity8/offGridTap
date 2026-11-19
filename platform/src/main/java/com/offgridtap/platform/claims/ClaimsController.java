package com.offgridtap.platform.claims;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.DeviceRequests;
import com.offgridtap.platform.issuing.IssuingController;
import com.offgridtap.platform.keys.IssuerKeys;
import com.offgridtap.platform.settlement.TimedReleases;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.message.DeviceRequest;
import java.util.List;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Claim uploads (docs/api.md). Customers upload their log through a device-signed request;
 * merchants upload claims as they are: each acceptance is signed by a registered POS key, and
 * a replayed upload changes nothing.
 */
@RestController
@RequestMapping(path = "/v1", produces = IssuingController.CBOR)
public class ClaimsController {

    private static final int MAX_CLAIMS = 256;
    private static final int MAX_BUNDLE = 16 * 1024;

    private final DeviceRequests requests;
    private final ClaimsEngine engine;
    private final Reviews reviews;
    private final IssuerKeys issuer;
    private final TimedReleases timedReleases;

    public ClaimsController(DeviceRequests requests, ClaimsEngine engine, Reviews reviews, IssuerKeys issuer,
            TimedReleases timedReleases) {
        this.requests = requests;
        this.engine = engine;
        this.reviews = reviews;
        this.issuer = issuer;
        this.timedReleases = timedReleases;
    }

    /** Customer: the whole log plus every acceptance the phone holds. */
    @PostMapping(path = "/logs", consumes = IssuingController.CBOR)
    public byte[] uploadLog(@RequestBody byte[] body) {
        DeviceRequests.Verified v = requests.verify(body, DeviceRequest.UPLOAD_LOG);
        CborValue.Map p = v.request().payload();
        ClaimsEngine.Outcome o = engine.ingest(CborMaps.bytes(p, 0, 1, MAX_BUNDLE),
                CborMaps.bytesList(p, 1, MAX_CLAIMS, 1024), ClaimsEngine.Source.CUSTOMER, v.deviceId());
        return encode(o.accepted(), o.duplicates(), o.refused(), o.conflict());
    }

    /** Merchant: claims, each a bundle and the acceptance for its last entry. */
    @PostMapping(path = "/claims", consumes = IssuingController.CBOR)
    public byte[] uploadClaims(@RequestBody byte[] body) {
        List<CborValue> items = CborMaps.array(CborMaps.decode(body), 0, MAX_CLAIMS);
        int accepted = 0;
        int duplicates = 0;
        int refused = 0;
        boolean conflict = false;
        for (CborValue item : items) {
            if (!(item instanceof CborValue.Map m)) {
                throw ApiException.badRequest("MALFORMED");
            }
            try {
                ClaimsEngine.Outcome o = engine.ingest(CborMaps.bytes(m, 0, 1, MAX_BUNDLE),
                        List.of(CborMaps.bytes(m, 1, 1, 1024)), ClaimsEngine.Source.MERCHANT, null);
                accepted += o.accepted();
                duplicates += o.duplicates();
                refused += o.refused();
                conflict |= o.conflict();
            } catch (ApiException e) {
                // One bad claim doesn't sink the others in the batch.
                refused++;
            }
        }
        return encode(accepted, duplicates, refused, conflict);
    }

    /**
     * Customer, from any device: release my offline money (phone lost or away). Plain CBOR
     * {@code {0: partner token}}; the partner vouches for the customer. Answers the blocked batch
     * and when the release is due.
     */
    @PostMapping(path = "/batches/release", consumes = IssuingController.CBOR)
    public byte[] requestTimedRelease(@RequestBody byte[] body) {
        String token = new String(CborMaps.bytes(CborMaps.decode(body), 0, 1, 512),
                java.nio.charset.StandardCharsets.UTF_8);
        TimedReleases.Requested r = timedReleases.request(token);
        return CborMaps.builder().bytes(0, r.batchId()).uint(1, r.releaseDueAt()).encode();
    }

    /**
     * Sandbox only, until there is an authenticated back office: resolve a review case.
     * Body {@code {0: 1}} approves, {@code {0: 2}} rejects. A resolved case can't be changed.
     */
    @PostMapping(path = "/admin/reviews/{caseId}", consumes = IssuingController.CBOR)
    public byte[] resolveReview(@PathVariable long caseId, @RequestBody byte[] body) {
        if (issuer.environment() != IssuerKeys.Environment.SANDBOX) {
            throw ApiException.notFound("NOT_AVAILABLE");
        }
        long d = CborMaps.uint(CborMaps.decode(body), 0);
        if (d != 1 && d != 2) {
            throw ApiException.badRequest("MALFORMED");
        }
        try {
            reviews.resolve(caseId, d == 1 ? Reviews.Decision.APPROVE : Reviews.Decision.REJECT);
        } catch (Reviews.NotOpen e) {
            throw ApiException.conflict("NOT_OPEN");
        }
        return CborMaps.builder().uint(0, d).encode();
    }

    private static byte[] encode(int accepted, int duplicates, int refused, boolean conflict) {
        return CborMaps.builder()
                .uint(0, accepted)
                .uint(1, duplicates)
                .uint(2, refused)
                .uint(3, conflict ? 1 : 0)
                .encode();
    }
}
