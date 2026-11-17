package com.offgridtap.protocol.verify;

/**
 * Why a verifier declined. Stable codes: SDKs report these to partners and telemetry instead of
 * logging message contents. The check number from docs/protocol.md is given where there is one.
 */
public enum Reason {
    // Shape
    MALFORMED,

    // Merchant checks
    CERT_SIGNATURE,          // 1
    NO_TRUSTED_TIME,         // 2: rebooted or never synced
    MERCHANT_NOT_SYNCED,     // 2
    BATCH_EXPIRED,           // 2
    STAMP_WRONG_BATCH,       // 2
    STAMP_SIGNATURE,         // 2
    STAMP_STALE,             // 2
    BLOCKED,                 // 3
    ENTRY_NUMBERING,         // 4
    PAY_USES_CLOSE_KEY,      // 4
    ENTRY_BATCH_MISMATCH,    // 4: entry names another batch
    ENTRY_SIGNATURE,         // 5
    HASH_LINK,               // 6
    ENTRY_AFTER_CLOSE,       // 7
    AMOUNT_INVALID,          // 8
    RUNNING_TOTAL_MISMATCH,  // 8
    OVER_LIMIT,              // 9
    VOID_LIST_INVALID,       // 10
    NOT_A_PAYMENT,           // 11
    REQUEST_NOT_OPEN,        // 11 and request rule 2
    REQUEST_ALREADY_USED,    // request rule 4
    REQUEST_MISMATCH,        // 11
    MERCHANT_LIMIT,          // 12

    // Customer checks, tap 1
    CREDENTIAL_SIGNATURE,
    CREDENTIAL_EXPIRED,
    REQUEST_SIGNATURE,
    INSUFFICIENT_ROOM,
    NO_PAY_KEY_LEFT,

    // Customer checks, acceptance record
    ACCEPTANCE_SIGNATURE,
    ACCEPTANCE_MISMATCH
}
