package com.offgridtap.mockpartner;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The mock bank's books. Amounts are kobo. Thread-safe by a single lock. */
@Component
public class Bank {

    public enum HoldStatus { ACTIVE, RELEASED, EXPIRED }

    public record Account(String customerId, long balance, long held) {
        long available() {
            return balance - held;
        }
    }

    public record Hold(String ref, String customerId, long amount, long captured, long released,
            long expiresAt, HoldStatus status) {
        /** Still reserved: neither captured nor released. */
        long outstanding() {
            return amount - captured - released;
        }
    }

    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, String> tokens = new HashMap<>();
    private final Map<String, Hold> holds = new HashMap<>();
    private final Map<String, String> holdByIdempotencyKey = new HashMap<>();
    private final Map<String, Long> paidOut = new HashMap<>();
    private boolean down;

    public synchronized Account openAccount(String customerId, long balance) {
        Account a = new Account(customerId, balance, 0);
        accounts.put(customerId, a);
        return a;
    }

    /** What the partner's own app gets after the customer logs in; handed to OffGridTap at enrolment. */
    public synchronized String issueToken(String customerId) {
        requireUp();
        account(customerId);
        String token = "tok_" + HexFormat.of().formatHex(random(16));
        tokens.put(token, customerId);
        return token;
    }

    public synchronized String customerForToken(String token) {
        requireUp();
        String id = tokens.get(token);
        if (id == null) {
            throw new Refused("unknown customer token");
        }
        return id;
    }

    /**
     * Places a hold. If the available balance is below {@code amount}, the whole available
     * balance is held (Model C rule). Repeating the same idempotency key returns the same hold.
     */
    public synchronized Hold placeHold(String customerId, long amount, long expiresAt, String idempotencyKey) {
        requireUp();
        String existing = holdByIdempotencyKey.get(idempotencyKey);
        if (existing != null) {
            return holds.get(existing);
        }
        Account a = account(customerId);
        long held = Math.min(amount, a.available());
        if (held <= 0) {
            throw new Refused("no available balance");
        }
        accounts.put(customerId, new Account(customerId, a.balance(), a.held() + held));
        Hold h = new Hold("HOLD-" + HexFormat.of().formatHex(random(6)), customerId, held, 0, 0, expiresAt,
                HoldStatus.ACTIVE);
        holds.put(h.ref(), h);
        holdByIdempotencyKey.put(idempotencyKey, h.ref());
        return h;
    }

    public synchronized Hold hold(String ref) {
        requireUp();
        Hold h = holds.get(ref);
        if (h == null) {
            throw new Refused("unknown hold");
        }
        return h;
    }

    /** Moves money from the hold to the merchant's settlement account. */
    public synchronized Hold capture(String ref, long amount, String merchantAccount) {
        Hold h = hold(ref);
        if (h.status() != HoldStatus.ACTIVE || amount <= 0 || amount > h.outstanding()) {
            throw new Refused("cannot capture " + amount + " from " + ref);
        }
        Account a = account(h.customerId());
        accounts.put(a.customerId(), new Account(a.customerId(), a.balance() - amount, a.held() - amount));
        paidOut.merge(merchantAccount, amount, Long::sum);
        Hold updated = new Hold(h.ref(), h.customerId(), h.amount(), h.captured() + amount, h.released(),
                h.expiresAt(), h.status());
        holds.put(ref, updated);
        return updated;
    }

    /** Returns part or all of the outstanding hold to the customer's available balance. */
    public synchronized Hold release(String ref, long amount) {
        Hold h = hold(ref);
        if (amount < 0 || amount > h.outstanding()) {
            throw new Refused("cannot release " + amount + " from " + ref);
        }
        Account a = account(h.customerId());
        accounts.put(a.customerId(), new Account(a.customerId(), a.balance(), a.held() - amount));
        long released = h.released() + amount;
        HoldStatus status = h.amount() - h.captured() - released == 0 ? HoldStatus.RELEASED : h.status();
        Hold updated = new Hold(h.ref(), h.customerId(), h.amount(), h.captured(), released, h.expiresAt(), status);
        holds.put(ref, updated);
        return updated;
    }

    public synchronized Account account(String customerId) {
        Account a = accounts.get(customerId);
        if (a == null) {
            throw new Refused("unknown customer");
        }
        return a;
    }

    /** Simulates a partner outage: every call fails until switched back. */
    public synchronized void setDown(boolean down) {
        this.down = down;
    }

    private void requireUp() {
        if (down) {
            throw new IllegalStateException("partner unavailable");
        }
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
