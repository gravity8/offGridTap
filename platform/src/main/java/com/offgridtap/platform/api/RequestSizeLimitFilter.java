package com.offgridtap.platform.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Caps the size of any {@code /v1/**} request body, so no phone, merchant or anonymous caller can
 * make the platform buffer an unbounded body. The controllers read the whole body with
 * {@code @RequestBody byte[]}; without this cap one large POST exhausts the heap
 * (an OutOfMemoryError was reproduced with a ~400 MB body to {@code /v1/claims}).
 *
 * <p>The cap is enforced two ways: a request whose declared {@code Content-Length} is over the
 * cap is refused before the body is read; and the body stream itself is wrapped so that a chunked
 * or dishonest-length body throws the moment it reads past the cap. The cap is well above the
 * largest honest request (256 claims of a ~16 KB bundle each on {@code /v1/claims}).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    /** 8 MiB: above the largest honest body, far below what one request may allocate. */
    public static final long MAX_REQUEST_BYTES = 8L * 1024 * 1024;

    private static final String CODE = "PAYLOAD_TOO_LARGE";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, jakarta.servlet.ServletException {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) {
            response.setStatus(413);
            response.setHeader(ApiErrors.HEADER, CODE);
            return;
        }
        chain.doFilter(new LimitedRequest(request), response);
    }

    /** Wraps a request so its body stream is capped while it is read. */
    private static final class LimitedRequest extends HttpServletRequestWrapper {
        LimitedRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            ServletInputStream delegate = super.getInputStream();
            LimitingInputStream limited = new LimitingInputStream(delegate, MAX_REQUEST_BYTES);
            return new ServletInputStream() {
                @Override
                public int read() throws IOException {
                    return limited.read();
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    return limited.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return delegate.isFinished();
                }

                @Override
                public boolean isReady() {
                    return delegate.isReady();
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    delegate.setReadListener(readListener);
                }
            };
        }
    }

    /**
     * Counts bytes read and throws {@link ApiException#payloadTooLarge} once more than {@code max}
     * has been consumed, so nothing unbounded is ever buffered. Package-private for testing.
     */
    static final class LimitingInputStream extends FilterInputStream {
        private final long max;
        private long count;

        LimitingInputStream(InputStream in, long max) {
            super(in);
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                add(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                add(n);
            }
            return n;
        }

        private void add(long n) {
            count += n;
            if (count > max) {
                throw ApiException.payloadTooLarge(CODE);
            }
        }
    }
}
