package com.offgridtap.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.ReaderSession;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The payer must see the exact amount and the verified merchant name before they authenticate:
 * that consent is what the single-use signature stands for. Tap 1 delivers the request inside the
 * card service, so the wallet has to expose it to the app; until it does, no payer screen can say
 * "Pay ₦X to <merchant>".
 */
class PendingRequestTest {

    @Test
    void tapOneExposesTheVerifiedAmountAndMerchantUntilThePaymentCompletes() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(1_500_000);
        assertTrue(c.keepOfflineReady(1_000_000).isOk());
        Sim.Merchant m = sim.merchant("David's Stall");

        assertNull(c.wallet.pendingRequest(), "nothing to approve before a tap");

        assertEquals(ReaderSession.Tap1Outcome.DELIVERED, Sim.tap1(m, c, m.request(150_000)));
        CustomerWallet.PendingRequest p = c.wallet.pendingRequest();
        assertNotNull(p, "tap 1 leaves a request waiting for approval");
        assertEquals(150_000, p.amount(), "exactly the amount the merchant asked for");
        assertEquals("David's Stall", new String(p.merchantName(), StandardCharsets.UTF_8),
                "the name from the OffGridTap-signed merchant credential");
        assertTrue(!p.signed(), "not signed until the customer approves");

        assertTrue(c.wallet.approve().isOk());
        assertTrue(c.wallet.pendingRequest().signed(), "signed, waiting for tap 2");

        assertEquals(ReaderSession.Tap2Outcome.PAID, Sim.tap2(m, c).outcome);
        assertNull(c.wallet.pendingRequest(), "nothing pending once the merchant accepted");
    }

    // A request the wallet refuses (more than the room left) never reaches the payer's screen.
    @Test
    void aRefusedRequestIsNotShown() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(1_500_000);
        assertTrue(c.keepOfflineReady(100_000).isOk());
        Sim.Merchant m = sim.merchant("David's Stall");

        assertEquals(ReaderSession.Tap1Outcome.CUSTOMER_REFUSED, Sim.tap1(m, c, m.request(500_000)));
        assertNull(c.wallet.pendingRequest());
    }
}
