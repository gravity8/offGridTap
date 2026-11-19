# OffGridTap protocol test vectors (version 1)

These files are the contract. Every implementation of the protocol (the Java library in
`protocol/`, the Kotlin customer and merchant SDKs, any future backend service) must pass all of
them. The Java library replays them in `VectorsTest`.

> **No private key is ever committed, test keys included.** Verifying the vectors needs only
> public keys. The generator's private keys live in `private-keys.json`, which is gitignored and
> stays on the machine that generates the vectors.

| File | What an implementation must do |
|---|---|
| `public-keys.json` | Load the test public keys (uncompressed P-256; `device` signs API requests) and the three issuer key IDs. |
| `cbor.json` | `valid`: decode, re-encode, get identical bytes. `invalid`: reject (20 cases: non-shortest forms, wrong key order, duplicates, indefinite lengths, floats, text, tags, negatives, truncation). |
| `messages.json` | For each of the 8 messages (including `device_request`, the signed API request): build the body from `fields` and get exactly `body`; decode `envelope`; verify its signature with `signer`; SHA-256 of `envelope` equals `hash`. Key names in `signer` and `fields` (e.g. `"customer_1"`) refer to `public-keys.json`. |
| `invalid-messages.json` | Decode each `envelope` as `decode_as` and reject it (13 cases: a device request whose payload is not a map, encoding defects inside a correctly signed body, DER and high-S signatures, wrong envelope shape, wrong message type). |
| `merchant-verdicts.json` | Build the merchant context from `context`, run the merchant checks on `bundle`, and get `expected`: `ACCEPT`, `RESEND`, or `DECLINE` with `reason` (35 cases: every check, the request rules, the re-send rule). |
| `customer-verdicts.json` | `tap1`: verify `message` and get `expected` (8 cases). `acceptance`: verify `acceptance` against `credential` and `own_entry` (4 cases). |
| `nfc.json` | Build the listed APDUs byte for byte; split `message` at `chunk_size` into exactly `chunks`; reassemble `get_answers` back into `message`. |

All byte values are lowercase hex. Times are Unix seconds; amounts are kobo. Decline reasons
are the names in `protocol/src/main/java/com/offgridtap/protocol/verify/Reason.java`.

## Regenerating

```bash
gradle :protocol:generateVectors
```

Only when the protocol changes on purpose. Keys are kept from your local `private-keys.json` if
it exists; on a machine without it, fresh keys are generated and every vector changes. With the
same keys, bodies, hashes of bodies and verdicts are stable, but ECDSA signatures are randomized: every
envelope, and every hash that covers an envelope, changes on each run. Commit the regenerated
files together with the protocol change, and tell the SDK team.

The generator runs every case through the Java library and refuses to write a file if any
result differs from the expected one, so a wrong expectation can't become part of the contract.
