package com.offgridtap.platform.partner;

import java.time.Duration;
import java.util.Map;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Talks to a partner's hold API over HTTP (JSON). In development: the mock bank. */
public final class HttpHoldAdapter implements HoldAdapter {

    private record PlaceHold(String customerId, long amount, long expiresAt, String idempotencyKey) {
    }

    private record Amount(long amount, String releaseId) {
    }

    private record CaptureRequest(long amount, String captureId) {
    }

    private record PayoutRequest(String payoutId, long amount, String account) {
    }

    private record TokenCheck(String token) {
    }

    private final RestClient http;

    /** Header carrying the shared secret the mock bank requires (a real partner would use mTLS). */
    public static final String PARTNER_TOKEN_HEADER = "X-OffGridTap-Partner-Token";

    /** @param partnerToken sent on every call; blank sends none */
    public HttpHoldAdapter(String baseUrl, String partnerToken) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        RestClient.Builder b = RestClient.builder().baseUrl(baseUrl).requestFactory(factory);
        if (partnerToken != null && !partnerToken.isBlank()) {
            b.defaultHeader(PARTNER_TOKEN_HEADER, partnerToken);
        }
        this.http = b.build();
    }

    @Override
    public String customerForToken(String token) throws PartnerRefused, PartnerUnavailable {
        Map<?, ?> r = call(() -> http.post().uri("/customer-tokens/verify").body(new TokenCheck(token))
                .retrieve().body(Map.class));
        return (String) r.get("customerId");
    }

    @Override
    public Hold place(String customerId, long amount, long expiresAt, String idempotencyKey)
            throws PartnerRefused, PartnerUnavailable {
        return call(() -> http.post().uri("/holds").body(new PlaceHold(customerId, amount, expiresAt, idempotencyKey))
                .retrieve().body(Hold.class));
    }

    @Override
    public Hold check(String holdRef) throws PartnerRefused, PartnerUnavailable {
        return call(() -> http.get().uri("/holds/{ref}", holdRef).retrieve().body(Hold.class));
    }

    @Override
    public java.util.List<Hold> holdsPlacedBefore(long placedBefore) throws PartnerUnavailable {
        try {
            Hold[] holds = call(() -> http.get().uri("/holds?placedBefore={t}", placedBefore).retrieve()
                    .body(Hold[].class));
            return java.util.List.of(holds);
        } catch (PartnerRefused e) {
            throw new PartnerUnavailable("hold listing refused", e);
        }
    }

    @Override
    public Release release(String holdRef, long amount, String releaseId) throws PartnerRefused, PartnerUnavailable {
        return call(() -> http.post().uri("/holds/{ref}/release", holdRef).body(new Amount(amount, releaseId))
                .retrieve().body(Release.class));
    }

    @Override
    public java.util.Optional<Release> releaseStatus(String releaseId) throws PartnerUnavailable {
        try {
            return java.util.Optional.of(call(() -> http.get().uri("/releases/{id}", releaseId).retrieve()
                    .body(Release.class)));
        } catch (PartnerRefused e) {
            return java.util.Optional.empty();
        }
    }

    @Override
    public Capture capture(String holdRef, long amount, String captureId) throws PartnerRefused, PartnerUnavailable {
        return call(() -> http.post().uri("/holds/{ref}/capture", holdRef).body(new CaptureRequest(amount, captureId))
                .retrieve().body(Capture.class));
    }

    @Override
    public java.util.Optional<Capture> captureStatus(String captureId) throws PartnerUnavailable {
        try {
            return java.util.Optional.of(call(() -> http.get().uri("/captures/{id}", captureId).retrieve()
                    .body(Capture.class)));
        } catch (PartnerRefused e) {
            return java.util.Optional.empty();
        }
    }

    @Override
    public Payout payout(String payoutId, long amount, String account) throws PartnerRefused, PartnerUnavailable {
        return call(() -> http.post().uri("/payouts").body(new PayoutRequest(payoutId, amount, account))
                .retrieve().body(Payout.class));
    }

    @Override
    public java.util.Optional<Payout> payoutStatus(String payoutId) throws PartnerUnavailable {
        try {
            return java.util.Optional.of(call(() -> http.get().uri("/payouts/{id}", payoutId).retrieve()
                    .body(Payout.class)));
        } catch (PartnerRefused e) {
            return java.util.Optional.empty();
        }
    }

    private interface Call<T> {
        T run();
    }

    /** 4xx: the partner refused. Anything else (5xx, timeout, connection): unavailable. */
    private static <T> T call(Call<T> c) throws PartnerRefused, PartnerUnavailable {
        try {
            T result = c.run();
            if (result == null) {
                throw new PartnerUnavailable("empty partner response", null);
            }
            return result;
        } catch (HttpClientErrorException e) {
            throw new PartnerRefused("partner refused: HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            throw new PartnerUnavailable("partner unavailable", e);
        }
    }
}
