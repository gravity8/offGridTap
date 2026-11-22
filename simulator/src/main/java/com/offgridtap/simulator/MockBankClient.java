package com.offgridtap.simulator;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The mock bank's development endpoints: open an account, get a customer token, read balances.
 * JSON is tiny and fixed here, so it's written and read by hand (no JSON library in the simulator).
 */
public final class MockBankClient {

    private final String baseUrl;
    private final HttpClient http = HttpClient.newHttpClient();

    public MockBankClient(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /** {@code customerId} must be a plain identifier (letters, digits, dashes). */
    public void openAccount(String customerId, long balance) throws IOException {
        post("/dev/accounts", "{\"customerId\":\"" + safe(customerId) + "\",\"balance\":" + balance + "}");
    }

    public String token(String customerId) throws IOException {
        return field(post("/dev/accounts/" + safe(customerId) + "/token", ""), "token");
    }

    public long held(String customerId) throws IOException {
        return Long.parseLong(field(get("/dev/accounts/" + safe(customerId)), "held"));
    }

    public long balance(String customerId) throws IOException {
        return Long.parseLong(field(get("/dev/accounts/" + safe(customerId)), "balance"));
    }

    public void outage(boolean down) throws IOException {
        post("/dev/outage/" + down, "");
    }

    /** Outage of one operation: "capture" or "payout". */
    public void outage(String op, boolean down) throws IOException {
        post("/dev/outage/" + op + "/" + down, "");
    }

    /** The bank performs the operation but its answer is lost. */
    public void loseResponse(String op, boolean on) throws IOException {
        post("/dev/lose-response/" + op + "/" + on, "");
    }

    public long paidTo(String account) throws IOException {
        if (!account.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("bad account");
        }
        return Long.parseLong(field(get("/dev/paid/" + account), "paid"));
    }

    public long captured(String holdRef) throws IOException {
        if (!holdRef.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("bad hold ref");
        }
        return Long.parseLong(field(get("/dev/holds/" + holdRef + "/captured"), "captured"));
    }

    /** Resizes the reserve hold to {@code outstanding}; returns what was outstanding before. */
    public long setReserve(long outstanding) throws IOException {
        return Long.parseLong(field(post("/dev/reserve/" + outstanding, ""), "previous"));
    }

    /** Places a hold directly at the bank, as if issuing placed it and then failed. Returns its ref. */
    public String placeHold(String customerId, long amount, long expiresAt, String idempotencyKey) throws IOException {
        return field(post("/holds", "{\"customerId\":\"" + safe(customerId) + "\",\"amount\":" + amount
                + ",\"expiresAt\":" + expiresAt + ",\"idempotencyKey\":\"" + safe(idempotencyKey) + "\"}"), "ref");
    }

    /** As if the bank itself released part of a hold (e.g. an account freeze or a bank-side error). */
    public void releaseHold(String holdRef, long amount) throws IOException {
        if (!holdRef.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("bad hold ref");
        }
        post("/holds/" + holdRef + "/release", "{\"amount\":" + amount + "}");
    }

    private String post(String path, String json) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private String get(String path) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET());
    }

    private String send(HttpRequest.Builder b) throws IOException {
        String token = System.getProperty("mockpartner.token", System.getenv("MOCKPARTNER_TOKEN"));
        if (token != null && !token.isBlank()) {
            b.header("X-OffGridTap-Partner-Token", token);
        }
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) {
                throw new IOException("mock bank: HTTP " + r.statusCode());
            }
            return r.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static String field(String json, String name) throws IOException {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"?([^\",}]+)").matcher(json);
        if (!m.find()) {
            throw new IOException("mock bank: no " + name);
        }
        return m.group(1);
    }

    private static String safe(String id) {
        if (!id.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("customer id must be letters, digits and dashes");
        }
        return id;
    }
}
