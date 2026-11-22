package com.offgridtap.mockpartner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The mock bank moves (pretend) money: it places and releases holds, pays out, and its /dev routes
 * open accounts and set balances. Deployed where others can reach it, every route needs a shared
 * secret, and a deploy that forgets to set one must refuse everything rather than serve it.
 */
class PartnerTokenFilterTest {

    private static final String TOKEN = "sandbox-partner-token-0123456789";

    private static MockFilterChain run(PartnerTokenFilter filter, String path, String token,
            MockHttpServletResponse res) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        if (token != null) {
            req.addHeader(PartnerTokenFilter.HEADER, token);
        }
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        return chain;
    }

    @Test
    void correctTokenIsLetThrough() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertNotNull(run(new PartnerTokenFilter(TOKEN), "/holds", TOKEN, res).getRequest());
    }

    @Test
    void payoutWithoutTokenIsRefused() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new PartnerTokenFilter(TOKEN), "/payouts", null, res);
        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    void devRoutesAreCoveredToo() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new PartnerTokenFilter(TOKEN), "/dev/accounts", "wrong-token-wrong-token", res);
        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    void noConfiguredTokenRefusesEverything() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new PartnerTokenFilter(""), "/holds", "anything", res);
        assertEquals(403, res.getStatus());
        assertNull(chain.getRequest());
    }

    // The host's health check can't send the secret, so the health probe alone is open. It says
    // only UP/DOWN; everything else, including the other actuator routes, still needs the token.
    @Test
    void healthProbeNeedsNoToken() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertNotNull(run(new PartnerTokenFilter(TOKEN), "/actuator/health", null, res).getRequest());
    }

    @Test
    void onlyTheExactHealthPathIsOpen() throws Exception {
        for (String path : new String[] {"/actuator", "/actuator/env", "/actuator/healthz",
                "/actuator/health/../../dev/accounts", "/actuator/health;/dev/accounts"}) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = run(new PartnerTokenFilter(TOKEN), path, null, res);
            assertEquals(401, res.getStatus(), path);
            assertNull(chain.getRequest(), path);
        }
    }

    @Test
    void weakTokenIsRejectedAtStartup() {
        assertThrows(IllegalStateException.class, () -> new PartnerTokenFilter("short"));
    }
}
