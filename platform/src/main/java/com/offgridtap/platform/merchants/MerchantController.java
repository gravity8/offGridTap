package com.offgridtap.platform.merchants;

import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.issuing.IssuingController;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Merchant POS calls (docs/api.md). */
@RestController
@RequestMapping(path = "/v1/merchants", produces = IssuingController.CBOR)
public class MerchantController {

    private final MerchantSyncService sync;

    public MerchantController(MerchantSyncService sync) {
        this.sync = sync;
    }

    /** Body: a DeviceRequest (endpoint 5) signed by the POS key. Answer: {0: signed MerchantSync}. */
    @PostMapping(path = "/sync", consumes = IssuingController.CBOR)
    public byte[] sync(@RequestBody byte[] body) {
        return CborMaps.builder().bytes(0, sync.sync(body)).encode();
    }
}
