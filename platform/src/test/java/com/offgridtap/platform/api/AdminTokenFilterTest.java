package com.offgridtap.platform.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The admin routes (register merchants and payout accounts, change limits, block customers, decide
 * review cases) have no other authentication yet. On a reachable sandbox, anyone could use them, so
 * they need a shared secret, and a deploy that forgets to set one must get them disabled, not open.
 */
class AdminTokenFilterTest {

    private static final String TOKEN = "sandbox-admin-token-0123456789";

    private static MockHttpServletRequest admin(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/admin/merchants");
        if (token != null) {
            req.addHeader(AdminTokenFilter.HEADER, token);
        }
        return req;
    }

    private static MockFilterChain run(AdminTokenFilter filter, MockHttpServletRequest req,
            MockHttpServletResponse res) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        return chain;
    }

    @Test
    void correctTokenIsLetThrough() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new AdminTokenFilter(TOKEN), admin(TOKEN), res);
        assertNotNull(chain.getRequest(), "the admin call goes through");
    }

    @Test
    void missingTokenIsRefused() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new AdminTokenFilter(TOKEN), admin(null), res);
        assertEquals(401, res.getStatus());
        assertEquals("ADMIN_TOKEN_INVALID", res.getHeader(ApiErrors.HEADER));
        assertNull(chain.getRequest());
    }

    @Test
    void wrongTokenIsRefused() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new AdminTokenFilter(TOKEN), admin(TOKEN + "x"), res);
        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
    }

    /** A deploy that never set a token gets the admin routes switched off, never left open. */
    @Test
    void noConfiguredTokenDisablesAdminRoutes() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new AdminTokenFilter(""), admin("anything"), res);
        assertEquals(403, res.getStatus());
        assertEquals("ADMIN_DISABLED", res.getHeader(ApiErrors.HEADER));
        assertNull(chain.getRequest());
    }

    /** Review decisions live under /v1/admin too, so they are covered by the same check. */
    @Test
    void reviewDecisionsAreCovered() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/admin/reviews/7");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new AdminTokenFilter(TOKEN), req, res);
        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
    }

    /** Phone and merchant endpoints are not affected. */
    @Test
    void otherRoutesNeedNoAdminToken() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/claims");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = run(new AdminTokenFilter(TOKEN), req, res);
        assertNotNull(chain.getRequest());
    }

    /** A short, guessable token is refused at startup rather than silently accepted. */
    @Test
    void weakTokenIsRejectedAtStartup() {
        assertThrows(IllegalStateException.class, () -> new AdminTokenFilter("short"));
    }
}
