package com.offgridtap.platform.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The request-size cap: a phone or merchant request can never make the platform buffer an
 * unbounded body. A proven attack sent a ~400 MB body to {@code /v1/claims} and triggered a
 * server-side OutOfMemoryError, because {@code @RequestBody byte[]} reads the whole body first.
 */
class RequestSizeLimitFilterTest {

    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter();

    /** A request declaring an oversized length (as a real container reports it). */
    private static MockHttpServletRequest oversized(String uri) {
        return new MockHttpServletRequest("POST", uri) {
            @Override
            public long getContentLengthLong() {
                return RequestSizeLimitFilter.MAX_REQUEST_BYTES + 1;
            }
        };
    }

    /** An oversized Content-Length is refused with 413 and the body is never read. */
    @Test
    void oversizedContentLengthIsRefusedWithoutReadingTheBody() throws Exception {
        MockHttpServletRequest req = oversized("/v1/claims");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(413, res.getStatus());
        assertEquals("PAYLOAD_TOO_LARGE", res.getHeader(ApiErrors.HEADER));
        assertFalse(chain.getRequest() != null, "chain must not run for an oversized request");
    }

    /** A normal request passes through unchanged. */
    @Test
    void normalRequestPassesThrough() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/challenge");
        req.setContent(new byte[] {1, 2, 3, 4});
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertTrue(chain.getRequest() != null, "chain runs for a normal request");
    }

    /** Non-/v1 paths are not filtered. */
    @Test
    void otherPathsAreNotFiltered() throws Exception {
        MockHttpServletRequest req = oversized("/actuator/health");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertTrue(chain.getRequest() != null, "only /v1 is capped");
    }

    /**
     * A body with no honest Content-Length (chunked, or a lying length) is capped while it is
     * read: the stream throws once more than the cap has been consumed, so nothing unbounded is
     * ever buffered. Tested on the stream directly with a small cap, to avoid huge allocations.
     */
    @Test
    void readingPastTheCapThrows() throws Exception {
        byte[] data = new byte[20];
        RequestSizeLimitFilter.LimitingInputStream in =
                new RequestSizeLimitFilter.LimitingInputStream(new ByteArrayInputStream(data), 10);
        ApiException e = assertThrows(ApiException.class, () -> in.readAllBytes());
        assertEquals(413, e.status());
        assertEquals("PAYLOAD_TOO_LARGE", e.code());
    }

    /** At or below the cap, the stream reads normally. */
    @Test
    void readingUpToTheCapIsFine() throws Exception {
        byte[] data = new byte[10];
        RequestSizeLimitFilter.LimitingInputStream in =
                new RequestSizeLimitFilter.LimitingInputStream(new ByteArrayInputStream(data), 10);
        assertEquals(10, in.readAllBytes().length);
    }
}
