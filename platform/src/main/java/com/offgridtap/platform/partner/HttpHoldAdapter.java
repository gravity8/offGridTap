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

    private record Amount(long amount, String merchantAccount) {
    }

    private record TokenCheck(String token) {
    }

    private final RestClient http;

    public HttpHoldAdapter(String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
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
    public Hold release(String holdRef, long amount) throws PartnerRefused, PartnerUnavailable {
        return call(() -> http.post().uri("/holds/{ref}/release", holdRef).body(new Amount(amount, null))
                .retrieve().body(Hold.class));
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
