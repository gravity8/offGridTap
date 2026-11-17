package com.offgridtap.mockpartner;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** JSON API of the mock bank. The {@code /dev} endpoints exist only for tests and the simulator. */
@RestController
public class BankController {

    public record PlaceHold(String customerId, long amount, long expiresAt, String idempotencyKey) {
    }

    public record Amount(long amount, String merchantAccount) {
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

    @GetMapping("/holds/{ref}")
    public Bank.Hold get(@PathVariable String ref) {
        return bank.hold(ref);
    }

    @PostMapping("/holds/{ref}/capture")
    public Bank.Hold capture(@PathVariable String ref, @RequestBody Amount r) {
        return bank.capture(ref, r.amount(), r.merchantAccount());
    }

    @PostMapping("/holds/{ref}/release")
    public Bank.Hold release(@PathVariable String ref, @RequestBody Amount r) {
        return bank.release(ref, r.amount());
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

    @PostMapping("/dev/outage/{down}")
    public void outage(@PathVariable boolean down) {
        bank.setDown(down);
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
