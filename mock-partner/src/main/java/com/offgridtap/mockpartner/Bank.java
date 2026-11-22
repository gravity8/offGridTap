package com.offgridtap.mockpartner;

import java.security.SecureRandom;
import java.time.Instant;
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
            long expiresAt, HoldStatus status, long placedAt) {
        /** Still reserved: neither captured nor released. */
        long outstanding() {
            return amount - captured - released;
        }
    }

    public record Capture(String captureId, String holdRef, long amount, String status) {
    }

    public record Payout(String payoutId, long amount, String account, String status) {
    }

    public record Release(String releaseId, String holdRef, long amount, String status) {
    }

    /** OffGridTap's loss reserve: an account at the partner with a standing hold to draw from. */
    public static final String RESERVE_ACCOUNT = "offgridtap-reserve";
    public static final String RESERVE_HOLD = "HOLD-RESERVE";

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
    private final Map<String, Capture> captures = new HashMap<>();
    private final Map<String, Payout> payouts = new HashMap<>();
    private final Map<String, Release> releases = new HashMap<>();
    private final java.util.Set<String> downOps = new java.util.HashSet<>();
    private final java.util.Set<String> loseResponseOps = new java.util.HashSet<>();
    private boolean down;

    public Bank() {
        long reserve = 100_000_000_00L;
        accounts.put(RESERVE_ACCOUNT, new Account(RESERVE_ACCOUNT, reserve, reserve));
        holds.put(RESERVE_HOLD, new Hold(RESERVE_HOLD, RESERVE_ACCOUNT, reserve, 0, 0, Long.MAX_VALUE, HoldStatus.ACTIVE,
                Instant.now().getEpochSecond()));
    }

    /** Dev: resizes the reserve's standing hold so {@code outstanding} kobo are left to draw. */
    public synchronized long setReserveOutstanding(long outstanding) {
        Hold h = holds.get(RESERVE_HOLD);
        long amount = h.captured() + h.released() + outstanding;
        holds.put(RESERVE_HOLD, new Hold(h.ref(), h.customerId(), amount, h.captured(), h.released(), h.expiresAt(),
                h.status(), h.placedAt()));
        Account a = accounts.get(RESERVE_ACCOUNT);
        accounts.put(RESERVE_ACCOUNT, new Account(a.customerId(), Math.max(a.balance(), outstanding), outstanding));
        return h.amount() - h.captured() - h.released();
    }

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
                HoldStatus.ACTIVE, Instant.now().getEpochSecond());
        holds.put(h.ref(), h);
        holdByIdempotencyKey.put(idempotencyKey, h.ref());
        return h;
    }

    /** Every hold placed before {@code placedBefore} (Unix seconds), for reconciliation. */
    public synchronized java.util.List<Hold> holdsPlacedBefore(long placedBefore) {
        requireUp();
        return holds.values().stream().filter(h -> h.placedAt() < placedBefore).toList();
    }

    public synchronized Hold hold(String ref) {
        requireUp();
        Hold h = holds.get(ref);
        if (h == null) {
            throw new Refused("unknown hold");
        }
        return h;
    }

    /**
     * Captures {@code amount} from the hold and keeps the rest of the hold in place (partial
     * capture). Repeating the same {@code captureId} returns the same capture and moves nothing.
     */
    public synchronized Capture capture(String ref, long amount, String captureId) {
        requireUp("capture");
        Capture existing = captures.get(captureId);
        if (existing != null) {
            if (!existing.holdRef().equals(ref) || existing.amount() != amount) {
                throw new Refused("capture id reused for a different capture");
            }
            return existing;
        }
        Hold h = hold(ref);
        if (h.status() != HoldStatus.ACTIVE || amount <= 0 || amount > h.outstanding()) {
            throw new Refused("cannot capture " + amount + " from " + ref);
        }
        Account a = account(h.customerId());
        accounts.put(a.customerId(), new Account(a.customerId(), a.balance() - amount, a.held() - amount));
        holds.put(ref, new Hold(h.ref(), h.customerId(), h.amount(), h.captured() + amount, h.released(),
                h.expiresAt(), h.status(), h.placedAt()));
        Capture c = new Capture(captureId, ref, amount, "CAPTURED");
        captures.put(captureId, c);
        loseResponseIf("capture");
        return c;
    }

    public synchronized Capture captureStatus(String captureId) {
        requireUp("capture");
        Capture c = captures.get(captureId);
        if (c == null) {
            throw new Refused("unknown capture");
        }
        return c;
    }

    /**
     * Pays captured money to a merchant's account (over NIBSS if it banks elsewhere). Separate
     * from capture: a capture can succeed and the payout still fail. Accounts starting with
     * "invalid" fail, as an invalid account number would. Idempotent by {@code payoutId}.
     */
    public synchronized Payout payout(String payoutId, long amount, String account) {
        requireUp("payout");
        Payout existing = payouts.get(payoutId);
        if (existing != null) {
            return existing;
        }
        if (amount <= 0) {
            throw new Refused("bad payout amount");
        }
        Payout p;
        if (account.startsWith("invalid")) {
            p = new Payout(payoutId, amount, account, "FAILED");
        } else {
            paidOut.merge(account, amount, Long::sum);
            // Same bank: an internal book transfer lands in the merchant's own account.
            Account a = accounts.get(account);
            if (a != null) {
                accounts.put(account, new Account(a.customerId(), a.balance() + amount, a.held()));
            }
            p = new Payout(payoutId, amount, account, "PAID");
        }
        payouts.put(payoutId, p);
        loseResponseIf("payout");
        return p;
    }

    public synchronized Payout payoutStatus(String payoutId) {
        requireUp("payout");
        Payout p = payouts.get(payoutId);
        if (p == null) {
            throw new Refused("unknown payout");
        }
        return p;
    }

    public synchronized long paidTo(String account) {
        return paidOut.getOrDefault(account, 0L);
    }

    public synchronized long capturedTotal(String holdRef) {
        return captures.values().stream().filter(c -> c.holdRef().equals(holdRef)).mapToLong(Capture::amount).sum();
    }

    /** Returns part or all of the outstanding hold to the customer's available balance. */
    /**
     * Releases {@code amount} of the hold, once per {@code releaseId}: repeating the ID returns
     * the same result and releases nothing more.
     */
    public synchronized Release release(String ref, long amount, String releaseId) {
        requireUp("release");
        Release existing = releases.get(releaseId);
        if (existing != null) {
            if (!existing.holdRef().equals(ref) || existing.amount() != amount) {
                throw new Refused("release id reused for a different release");
            }
            return existing;
        }
        release(ref, amount);
        Release r = new Release(releaseId, ref, amount, "RELEASED");
        releases.put(releaseId, r);
        loseResponseIf("release");
        return r;
    }

    public synchronized Release releaseStatus(String releaseId) {
        requireUp("release");
        Release r = releases.get(releaseId);
        if (r == null) {
            throw new Refused("unknown release");
        }
        return r;
    }

    /** A release with no ID (the bank acting on its own, e.g. a freeze or an error). */
    public synchronized Hold release(String ref, long amount) {
        Hold h = hold(ref);
        if (amount < 0 || amount > h.outstanding()) {
            throw new Refused("cannot release " + amount + " from " + ref);
        }
        Account a = account(h.customerId());
        accounts.put(a.customerId(), new Account(a.customerId(), a.balance(), a.held() - amount));
        long released = h.released() + amount;
        HoldStatus status = h.amount() - h.captured() - released == 0 ? HoldStatus.RELEASED : h.status();
        Hold updated = new Hold(h.ref(), h.customerId(), h.amount(), h.captured(), released, h.expiresAt(), status,
                h.placedAt());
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

    /** Outage of one operation only ("capture" or "payout"). */
    public synchronized void setDown(String op, boolean down) {
        if (down) {
            downOps.add(op);
        } else {
            downOps.remove(op);
        }
    }

    /** The operation is carried out, but its answer is lost (the caller sees an error). */
    public synchronized void setLoseResponse(String op, boolean on) {
        if (on) {
            loseResponseOps.add(op);
        } else {
            loseResponseOps.remove(op);
        }
    }

    private void requireUp() {
        if (down) {
            throw new IllegalStateException("partner unavailable");
        }
    }

    private void requireUp(String op) {
        requireUp();
        if (downOps.contains(op)) {
            throw new IllegalStateException(op + " unavailable");
        }
    }

    private void loseResponseIf(String op) {
        if (loseResponseOps.contains(op)) {
            throw new IllegalStateException(op + " done, response lost");
        }
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
