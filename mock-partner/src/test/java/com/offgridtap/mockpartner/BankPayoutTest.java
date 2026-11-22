package com.offgridtap.mockpartner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * A payout to an account this bank holds lands in that account, as an internal book transfer would;
 * a payout to any other account is only recorded (it left over NIBSS). The demo app relies on this
 * so the receiving phone's own balance goes up after settlement, and it must be paid exactly once.
 */
class BankPayoutTest {

    @Test
    void payoutToAnAccountOfThisBankCreditsItOnce() {
        Bank bank = new Bank();
        bank.openAccount("merchant-1", 10_000);

        bank.payout("pay-1", 2_500, "merchant-1");
        bank.payout("pay-1", 2_500, "merchant-1"); // retried: idempotent

        assertEquals(12_500, bank.account("merchant-1").balance());
        assertEquals(2_500, bank.paidTo("merchant-1"));
    }

    @Test
    void payoutElsewhereIsOnlyRecorded() {
        Bank bank = new Bank();
        bank.payout("pay-2", 1_000, "sandbox-abc");
        assertEquals(1_000, bank.paidTo("sandbox-abc"));
    }
}
