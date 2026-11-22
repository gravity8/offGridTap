package com.offgridtap.platform.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stopgap until there is an authenticated back office (deployment checklist step 9): every
 * {@code /v1/admin/**} call needs the shared secret {@code offgridtap.admin-token} in the
 * {@value #HEADER} header. Without a configured token the admin routes are disabled, never open, so a
 * deploy that forgets the setting is safe. Tokens are compared in constant time.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class AdminTokenFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-OffGridTap-Admin-Token";
    static final int MIN_LENGTH = 16;

    private final byte[] token;

    public AdminTokenFilter(@Value("${offgridtap.admin-token:}") String token) {
        if (!token.isBlank() && token.length() < MIN_LENGTH) {
            throw new IllegalStateException("offgridtap.admin-token must be at least " + MIN_LENGTH + " characters");
        }
        this.token = token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/admin/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (token == null) {
            refuse(response, 403, "ADMIN_DISABLED");
            return;
        }
        String sent = request.getHeader(HEADER);
        if (sent == null || !MessageDigest.isEqual(token, sent.getBytes(StandardCharsets.UTF_8))) {
            refuse(response, 401, "ADMIN_TOKEN_INVALID");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void refuse(HttpServletResponse response, int status, String code) {
        response.setStatus(status);
        response.setHeader(ApiErrors.HEADER, code);
    }
}
