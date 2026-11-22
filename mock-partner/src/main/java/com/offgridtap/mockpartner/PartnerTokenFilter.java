package com.offgridtap.mockpartner;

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
 * Every mock-bank route needs the shared secret {@code mockpartner.token} in the {@value #HEADER}
 * header: the partner API the platform calls (holds, captures, releases, payouts, token checks) and
 * the /dev test controls. Without a configured token the bank refuses everything, so a deploy that
 * forgets the setting is safe. A real partner would use mTLS or signed requests instead.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PartnerTokenFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-OffGridTap-Partner-Token";
    static final int MIN_LENGTH = 16;

    private final byte[] token;

    public PartnerTokenFilter(@Value("${mockpartner.token:}") String token) {
        if (!token.isBlank() && token.length() < MIN_LENGTH) {
            throw new IllegalStateException("mockpartner.token must be at least " + MIN_LENGTH + " characters");
        }
        this.token = token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The host's health check can't send the secret. Only this exact path is open; it answers
     * UP/DOWN without details, and every other actuator route still needs the token.
     */
    static final String HEALTH_PATH = "/actuator/health";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return HEALTH_PATH.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (token == null) {
            response.setStatus(403);   // no token configured: the bank is switched off
            return;
        }
        String sent = request.getHeader(HEADER);
        if (sent == null || !MessageDigest.isEqual(token, sent.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(401);
            return;
        }
        chain.doFilter(request, response);
    }
}
