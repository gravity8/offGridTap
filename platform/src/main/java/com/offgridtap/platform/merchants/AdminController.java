package com.offgridtap.platform.merchants;

import com.offgridtap.platform.api.ApiException;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.issuing.IssuingController;
import com.offgridtap.platform.keys.IssuerKeys;
import java.util.HexFormat;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sandbox-only back-office calls (docs/api.md), until there is an authenticated back office.
 * IDs in paths are hex. Bodies are CBOR maps.
 */
@RestController
@RequestMapping(path = "/v1/admin", produces = IssuingController.CBOR)
public class AdminController {

    private final AdminService admin;
    private final IssuerKeys issuer;

    public AdminController(AdminService admin, IssuerKeys issuer) {
        this.admin = admin;
        this.issuer = issuer;
    }

    /** {@code {0: limit in kobo}}: the POS's offline limit from its next sync. */
    @PostMapping(path = "/merchants/{merchantRef}/{posId}/limit", consumes = IssuingController.CBOR)
    public byte[] limit(@PathVariable String merchantRef, @PathVariable String posId, @RequestBody byte[] body) {
        sandboxOnly();
        long limit = CborMaps.uint(CborMaps.decode(body), 0);
        admin.setLimit(id(merchantRef), id(posId), limit);
        return CborMaps.builder().uint(0, limit).encode();
    }

    /** {@code {0: 1}} revokes the POS, {@code {0: 0}} lifts the revocation. */
    @PostMapping(path = "/merchants/{merchantRef}/{posId}/revoke", consumes = IssuingController.CBOR)
    public byte[] revoke(@PathVariable String merchantRef, @PathVariable String posId, @RequestBody byte[] body) {
        sandboxOnly();
        long flag = flag(body);
        admin.setRevoked(id(merchantRef), id(posId), flag == 1);
        return CborMaps.builder().uint(0, flag).encode();
    }

    /** {@code {0: 1}} blocks the customer, {@code {0: 0}} unblocks. */
    @PostMapping(path = "/customers/{customerRef}/block", consumes = IssuingController.CBOR)
    public byte[] block(@PathVariable String customerRef, @RequestBody byte[] body) {
        sandboxOnly();
        long flag = flag(body);
        admin.setCustomerBlocked(id(customerRef), flag == 1, "admin");
        return CborMaps.builder().uint(0, flag).encode();
    }

    private void sandboxOnly() {
        if (issuer.environment() != IssuerKeys.Environment.SANDBOX) {
            throw ApiException.notFound("NOT_AVAILABLE");
        }
    }

    private static long flag(byte[] body) {
        long f = CborMaps.uint(CborMaps.decode(body), 0);
        if (f > 1) {
            throw ApiException.badRequest("MALFORMED");
        }
        return f;
    }

    private static byte[] id(String hex) {
        try {
            byte[] b = HexFormat.of().parseHex(hex);
            if (b.length != 16) {
                throw ApiException.badRequest("MALFORMED");
            }
            return b;
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("MALFORMED");
        }
    }
}
