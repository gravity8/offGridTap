package com.offgridtap.mockpartner;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** JSON API of the mock bank. The {@code /dev} endpoints exist only for tests and the simulator. */
@RestController
public class BankController {

    public record PlaceHold(String customerId, long amount, long expiresAt, String idempotencyKey) {
    }

    public record Amount(long amount, String releaseId) {
    }

    public record CaptureRequest(long amount, String captureId) {
    }

    public record PayoutRequest(String payoutId, long amount, String account) {
    }

    public record TokenCheck(String token) {
    }

    public record NewAccount(String customerId, long balance) {
    }

    private final Bank bank;

    public BankController(Bank bank) {
        this.bank = bank;
    }

    @PostMapping("/holds")
    public Bank.Hold place(@RequestBody PlaceHold r) {
        return bank.placeHold(r.customerId(), r.amount(), r.expiresAt(), r.idempotencyKey());
    }

    /** Reconciliation: every hold placed before {@code placedBefore} (Unix seconds). */
    @GetMapping("/holds")
    public java.util.List<Bank.Hold> list(@RequestParam long placedBefore) {
        return bank.holdsPlacedBefore(placedBefore);
    }

    @GetMapping("/holds/{ref}")
    public Bank.Hold get(@PathVariable String ref) {
        return bank.hold(ref);
    }

    /** Partial capture: the rest of the hold stays in place. Idempotent by captureId. */
    @PostMapping("/holds/{ref}/capture")
    public Bank.Capture capture(@PathVariable String ref, @RequestBody CaptureRequest r) {
        return bank.capture(ref, r.amount(), r.captureId());
    }

    @GetMapping("/captures/{id}")
    public Bank.Capture captureStatus(@PathVariable String id) {
        return bank.captureStatus(id);
    }

    @PostMapping("/payouts")
    public Bank.Payout payout(@RequestBody PayoutRequest r) {
        return bank.payout(r.payoutId(), r.amount(), r.account());
    }

    @GetMapping("/payouts/{id}")
    public Bank.Payout payoutStatus(@PathVariable String id) {
        return bank.payoutStatus(id);
    }

    /** With a releaseId: idempotent, and its status can be looked up. Without: a bank-side release. */
    @PostMapping("/holds/{ref}/release")
    public Object release(@PathVariable String ref, @RequestBody Amount r) {
        return r.releaseId() == null ? bank.release(ref, r.amount()) : bank.release(ref, r.amount(), r.releaseId());
    }

    @GetMapping("/releases/{id}")
    public Bank.Release releaseStatus(@PathVariable String id) {
        return bank.releaseStatus(id);
    }

    @PostMapping("/customer-tokens/verify")
    public Map<String, String> verifyToken(@RequestBody TokenCheck r) {
        return Map.of("customerId", bank.customerForToken(r.token()));
    }

    // ---- development only ----

    @PostMapping("/dev/accounts")
    public Bank.Account open(@RequestBody NewAccount r) {
        return bank.openAccount(r.customerId(), r.balance());
    }

    @PostMapping("/dev/accounts/{id}/token")
    public Map<String, String> token(@PathVariable String id) {
        return Map.of("token", bank.issueToken(id));
    }

    @GetMapping("/dev/accounts/{id}")
    public Bank.Account account(@PathVariable String id) {
        return bank.account(id);
    }

    /** Resizes the reserve hold; answers what was outstanding before. */
    @PostMapping("/dev/reserve/{outstanding}")
    public Map<String, Long> reserve(@PathVariable long outstanding) {
        return Map.of("previous", bank.setReserveOutstanding(outstanding));
    }

    @PostMapping("/dev/outage/{down}")
    public void outage(@PathVariable boolean down) {
        bank.setDown(down);
    }

    @PostMapping("/dev/outage/{op}/{down}")
    public void outage(@PathVariable String op, @PathVariable boolean down) {
        bank.setDown(op, down);
    }

    @PostMapping("/dev/lose-response/{op}/{on}")
    public void loseResponse(@PathVariable String op, @PathVariable boolean on) {
        bank.setLoseResponse(op, on);
    }

    @GetMapping("/dev/paid/{account}")
    public Map<String, Long> paid(@PathVariable String account) {
        return Map.of("paid", bank.paidTo(account));
    }

    @GetMapping("/dev/holds/{ref}/captured")
    public Map<String, Long> captured(@PathVariable String ref) {
        return Map.of("captured", bank.capturedTotal(ref));
    }

    @ExceptionHandler(Bank.Refused.class)
    public ResponseEntity<Map<String, String>> refused(Bank.Refused e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> down(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
    }
}
