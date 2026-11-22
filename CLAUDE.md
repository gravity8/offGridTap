# OffGridTap

Offline bank-account payments at the point of sale in Nigeria. The customer and merchant
phones exchange signed messages over NFC with **no network at all**; money moves later,
once either phone reconnects. OffGridTap is B2B infrastructure for banks, microfinance
banks, wallets and licensed payment providers: a Customer SDK, a Merchant acceptance SDK,
and the OffGridTap platform (backend).

## Focus: Model C ("the partner holds")

We are building **Model C only** for now.

- The customer's own bank / MFB / wallet (the **partner**) places a **hold** on part of their
  balance. That held money is what they spend offline.
- No credit, no lending, nothing to recover. The **partner moves all the money**; OffGridTap
  only verifies and instructs. OffGridTap never holds or moves funds (that would be
  deposit-taking / payment processing and need CBN licences).
- Model A (OffGridTap guarantees, Mono direct debit) is the fallback; Model B (partner lends)
  is an option for lending banks. Mono appears only in Model A.
- **A and B will be built later; C is first.** Don't implement A or B now, but don't design
  them out: the protocol carries a `model` field (A, B or C) from day one, model-specific
  certificate fields are optional and present only for their model (e.g. `hold_ref` for C),
  and the platform talks to partners through one adapter interface with one implementation
  per model. The payment protocol itself is identical in all three.

**Naming conflict in the source docs:** the *Final Solution Design* calls the backing options
"Mode 1/2/3" (HOLD/BALANCE/CREDIT) and the certificate field `funding_mode`; the newer
*Models A, B and C* doc calls them "Model A/B/C" and the field `model`. **Model C == Mode 1
(HOLD).** Use "Model C" and the A/B/C doc as the source of truth; flag the field name when
fixing the protocol (Phase 0).

## Source documents

- `~/Downloads/OffGridTap Solution Design (Models A, B and C) (1).pdf` — 21 pp, Nov 5 2026.
  Newest; Model C focus. **Primary reference.**
- `~/Downloads/OffGridTap Final Solution Design (2).pdf` — 51 pp, Oct 26 2026 (rev. Nov 5).
  Full detail: key terms, edge cases, launch tests, hackathon plan. Its hackathon plan was
  written for the balance-backed mode; for Model C the A/B/C doc's demo applies.

Consider copying both into `docs/` so they live with the code.

## Architecture

```
Customer phone (Customer SDK: batch + keys)  <-- NFC, offline -->  Merchant phone (Acceptance SDK: verifies log)
            |                                                              |
            +--------------------- OffGridTap platform -------------------+
                 Device checks (attestation) · Batch issuer (certs, stamps)
                 Claims engine (verify, dedupe) · Adapters (one per model)
                 ledger · block list · loss reserve
                            |
            Partner (bank/MFB/wallet): holds, captures, pays merchant
                            |
            NIBSS (NIP) if merchant banks elsewhere -> Merchant's registered settlement account
            (same bank = internal book transfer, no NIBSS)
Regulators (CBN, FCCPC, NCC): licensing and rules, not in the transaction path.
```

Read it as a timeline: at the point of sale only NFC is active. Phones sync later in any
order. The platform then instructs the partner to capture from the hold and pay.

**Reliability = absorbing sync bursts.** After an outage, thousands of phones reconnect at
once and upload claims. The claims engine is the hot path: idempotent ingestion keyed on
`(batch_id, entry_no)`, a queue between upload and the partner capture call, retries that are
safe when the partner or NIBSS is down. Capture failures delay the merchant's money but never
cause a loss ("timing only").

## Core protocol (same in every model)

**Batch** = cap `L` (kobo) + `n` numbered single-use EC P-256 keys (10; 5 for hackathon),
created on the phone while online. One key is always kept back for CLOSE.
Each payment = **entry j** in the batch's log: signed by key j, carries hash of entry j−1
(entry 1 links to the certificate), records amount and running total.

Batch certificate fields: `batch_id`, `customer_ref` (pseudonymous, tied to one BVN/NIN),
`model` + `hold_ref`, device tier (A/B), `L` (kobo), `n` and `pk1…pkn` in order,
`issued_at`, `expires_at` (7 days), scheme version, OffGridTap signature.

Log entry fields: `version`, `batch_id`, `entry_no`, `prev_hash`, `type` (PAY | CLOSE),
`amount` (kobo; >0 for PAY, 0 for CLOSE), `running_total`, `void_list`, `merchant_ref`,
`pos_id`, `request_id`, `nonce` (unique payment number), `time` (phone time, never trusted),
signature by key j.

**Acceptance record** (merchant-signed): hash of entry j, merchant ID, POS ID, time. It is the
claim, whichever phone uploads it.

Rules that never bend: key j signs only entry j; no gaps; running total never falls and never
exceeds L; nothing follows CLOSE; a void list never changes a total.

### Offline payment flow
1. Merchant enters amount; customer taps. Customer phone checks merchant credential
   (OffGridTap-signed), shows verified merchant name.
2. Authenticated ECDH; everything after is encrypted.
3. Merchant sends merchant ID, POS ID, request ID, amount, currency, fresh nonce.
4. Customer confirms (amount fits `L − running_total`, unused key left) and authenticates.
5. Sign entry j; persist as **PENDING before sending anything** (outbox pattern).
6. Send cert, latest freshness stamp, entries 1..j−1, entry j — **chunked** (NFC APDU ≤ 255 B;
   full log is a few KB). Verify signatures only on the reassembled whole.
7. Merchant runs the 12 checks offline. 8. Merchant signs and returns acceptance record.
9. Customer marks entry j ACCEPTED. 10. Later, whichever phone is online first uploads.

### The 12 merchant checks (any failure = decline, never partial)
1. Cert has valid OffGridTap signature and supported version.
2. Batch not expired; latest freshness stamp validly signed and ≤ 48 h old (merchant clock);
   merchant phone synced within 12 h.
3. Customer, batch, device not on block list.
4. Entries 1..j, no gaps, j ≤ n.
5. Entry i signed by key i from the cert.
6. Every hash link matches; entry 1 links to cert.
7. Nothing follows CLOSE.
8. Amounts > 0 (0 only for CLOSE); running totals add up.
9. New running total ≤ L.
10. Void lists name only earlier pending entries and change no total.
11. New entry names this merchant, POS, request ID, nonce and exactly the requested amount.
12. Accepting won't exceed merchant's offline acceptance limit.

### Void list
If the link drops after signing, re-send the **same** entry while the request is open; never
sign a different one. Otherwise it stays PENDING (still counts against L). The next entry's
void list names every pending entry since the last accepted one. A merchant claiming a voided
entry → manual review; customer not charged until resolved.

### Settlement rules
- Either phone can deliver a claim; merchant's acceptance record is the proof. A customer-side
  PENDING entry is never a claim.
- Payout always to the merchant's **registered** account, never one named in an upload.
- One claim per `(batch_id, entry_no)`; re-uploads paid once.
- Two different entries in one position = broken hardware: pay both good-faith merchants from
  the loss reserve, block the device. "Different" means different **body bytes**; envelopes
  with identical bodies are the same entry and are deduplicated (see `docs/protocol.md`).
- Claim window 7 days by backend receive time. After it, unclaimed entries are released and
  never charged; late genuine claims → manual review.

### Freshness, closing, expiry
- Freshness stamp every 4 h while online (Model C: confirm hold still in place). Offline use
  stops 48 h after latest stamp. Hard expiry 7 days.
- CLOSE (reserved key, online): chains onto every entry, reveals final total T, frees `L − T`.
- Timed release (phone lost/away): block batch, wait 48 h after last stamp + 12 h merchant sync
  window (~60 h), release hold minus claims received. Late claims paid from loss reserve.

### Limits
- Per batch: total ≤ L, ≤ n payments. Per customer: one open batch across all apps/phones
  (BVN/NIN); Tier B gets half. Per merchant: ₦50,000 per 12 h sync window by default
  (₦20,000–₦100,000); zero if not synced in 12 h. Scheme-wide: no new batches once open
  exposure reaches what the loss reserve covers.

### Devices
Android only. Tier A = keys in StrongBox (full limit); Tier B = TEE (half). Qualifies only if:
attestation chain verifies to Google root and isn't revoked; verified boot on, bootloader
locked, app identity matches; usage limit 1 in the **hardware-enforced** list; model passed
OffGridTap's device tests. Everything else, and all iPhones, pay online only.

## Model C specifics

Setup: partner KYC → customer turns on "Keep offline money ready" and picks an amount (L, capped
by tier; whole balance held if lower) → device check + keys → **place hold** (amount, reference,
expiry ≥ 7 d batch + 7 d claim window + margin) → **certify only after partner confirms hold**.
Hold refused/timeout → discard keys, pay online. Certification fails → release hold.

- **Sync, don't close:** on reconnect the phone uploads new entries; claims captured from the
  hold; remaining room stays usable with no new hold or keys.
- **Capture:** per claim if partner supports partial capture; otherwise once at close.
- **Release online:** CLOSE → platform verifies, finds T → partner releases `L − T` → online
  payment proceeds → re-arm (new keys, new hold) if the setting is on.
- **Release from another device:** can't spend or CLOSE; can request a timed release.

Partner adapter must support: place hold; check status (with notifications); capture
(partial if possible); release part/all; guarantee nothing else releases the hold early.
Build against a **mock partner** with place / check / capture / release endpoints.

Losses OffGridTap still carries (paid from loss reserve held at the partner): conflicting
entries, late claim after timed release, hold broken by court order/freeze. Partner outage at
capture = retry, timing only.

## Decisions made (chat, Nov 2026)

- **Auth = device lock-screen PIN or strong biometric**, hardware-enforced:
  `AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL`, auth required on every use,
  `setInvalidatedByBiometricEnrollment(false)`. Enrolment requires a lock screen; removing it
  invalidates keys (batch dies → timed release). Backend confirms the auth requirement is in the
  hardware-enforced attestation list. No custom in-app PIN as the security layer.
- **`setMaxUsageCount(1)` ⇒ minimum Android 12 (API 31).** Add to Tier A/B eligibility.
- **Two-tap NFC flow.** Tap 1: request (amount, merchant, nonce) arrives, field drops, customer
  authenticates. Tap 2: signed entry sent. Request and signed response are separate exchanges.
  One long tap is only an optimisation. *This diverges from both docs' single continuous
  exchange — update the spec.*
- **SDKs are in-process libraries** (AAR via a private Maven repo), not hosted services. No
  network during payment. Can't hotfix phones, so control lives server-side: min supported SDK
  version, block list, remote limits; refusing stamps kills an SDK version offline within 48 h.
  Every message carries a `version`.
- **Security never relies on secret code.** Trust root is the issuer key in KMS/HSM. Keep the
  SDK thin; underwriting, limits, fraud rules and claims stay on the server.
- **Encoding: deterministic CBOR** (RFC 8949 §4.2.1 core deterministic encoding), never JSON.
  These rules are mandatory for every implementation (backend, simulator, both SDKs):
  1. **Sign and hash the bytes you received, never re-encoded bytes.** Store every entry exactly
     as received. `prev_hash` is the SHA-256 of the previous entry's stored bytes, and signatures
     are checked against those same bytes. Canonical encoding then protects us without being a
     single point of failure.
  2. **Reject non-canonical input.** The merchant and the backend refuse any entry not in
     deterministic form: wrong key order, non-shortest integers, indefinite lengths. This stops
     one entry being encoded two ways with two different hashes.
  3. **Tiny CBOR subset only:** unsigned integers, byte strings, arrays, and maps with integer
     keys. No floats (amounts are integer kobo), no text strings in signed data (IDs are byte
     strings; currency is a number), no tags. We write our own encoder and strict decoder
     (a couple hundred lines). If a library is ever used, verify it against our test vectors
     first; many libraries are not deterministic by default.
  4. **Signatures are raw 64-byte `r||s`, low-S.** Android Keystore emits variable-length DER
     (~70–72 bytes); convert to raw `r||s` before storing or sending, so every signature has one
     size and one encoding. Convert back to DER only at the `java.security.Signature` call
     boundary. ECDSA is malleable (`(r, n−s)` is also valid), so every signer normalizes `s` to
     `min(s, n−s)` and every decoder rejects high-S. Neither Keystore nor KMS does this for you.
  5. **A CDDL schema for each message type**, and test vectors generated from it: valid
     examples plus deliberately broken ones (wrong key order, long-form integers, an extra
     field) that every implementation must reject.
- **Root of trust (Phase 4).** One OffGridTap root public key per environment ships in the
  app/SDK (`RootKey`, passed to `CustomerWallet.open` / `MerchantTerminal.open`). Every other
  OffGridTap key reaches phones only in a root-signed `KeyList` whose version never goes down.
  The root signs only key lists and stays offline (sandbox: a gitignored local file).
- **Merchant sync is signed and authenticated (Phase 4).** POS-signed request over a platform
  nonce; answer signed by the `SYNC` key with time, block list, limit, sync sequence and a 72 h
  credential. Acceptances carry `sync_seq`; limits are enforced again at claim time per window.
- **Backend is Java.** The shared protocol library (encode, hash, sign, verify, the 12 checks)
  is written once in Java and used by both the backend and the Android SDKs (Kotlin calls it
  directly). It must stay Android-compatible: Java 11 language level, only `java.*` APIs that
  exist on Android API 31 (no `HexFormat`, no JDK 17+ APIs), crypto via `java.security`
  (`SHA256withECDSA`, P-256), no backend frameworks or heavy dependencies.

## Security rules (full list: `docs/threat-model.md`)

- **Assume every phone, host app and merchant is hostile.** Trust rests only on the phone's
  secure hardware (single-use keys, per-use auth) and our server-side signing keys.
- **Nothing an SDK computes is trusted unless a hardware key signed it.** Merchant re-checks the
  whole log; backend re-checks everything again. Never add a "the SDK already checked this"
  shortcut, in any layer.
- **Separate OffGridTap keys per job:** batch certificates, freshness stamps, merchant
  credentials. Every signed object carries a key ID; verifiers check key purpose and revocation.
- **Never commit or push a secret: private keys (test keys included), credentials, tokens,
  `.env` files, keystores.** Secrets live in gitignored files (see `.gitignore`); committed
  files hold public keys only. If a secret is ever committed, stop, tell the user, rotate it,
  and remove it from history. Check `git status` and the staged diff for key material before
  every commit.
- **Never log** keys, full entries, BVN/NIN, amounts or merchant names — SDK logs end up in
  partners' crash reporters. Error codes only. (Nigeria Data Protection Act 2023.)
- **Near-zero dependencies.** `protocol` has no runtime dependencies; SDKs bundle nothing a host
  app might also ship (e.g. OkHttp).
- **No phone wall clock is trusted.** "Now" = server time at last sync + monotonic elapsed time
  (`SystemClock.elapsedRealtime`); after a reboot, sync before accepting offline.
- **Sandbox and production use separate keys and trusted-key lists.**
- **SQL time parameters are `Times.sql(instant)` (UTC `OffsetDateTime`), never
  `java.sql.Timestamp`**, which is sent without a zone and shifts by the server's offset. Due
  times come from the application clock, not the database's `now()`. Platform tests run in
  `Africa/Lagos` so a regression shows on any machine.
- Every threat-model control comes with a test that proves it.

## Build order (platform first, contract before platform)

- [x] **Phase 0 — Protocol contract.** Byte layouts for batch cert, freshness stamp, log entry,
  acceptance record, NFC chunks (two-tap). Shared library: encode, hash, sign, verify. **Test
  vectors** (exact bytes, hashes, signatures) every implementation must reproduce.
- [x] **Phase 1 — Phone simulator (CLI).** Software keys. Enrol, receive batch, sign entries, run
  the 12 checks, sign acceptances, upload claims. Reference impl for the mobile engineer.
  Load test (50,000 phones reconnecting) moved to Phase 2/3: it needs the real backend.
- [x] **Phase 2 — Issuing.** Attestation verifier (Google `keyattestation` 0.4 + our policy) →
  enrolment → batch issuance → freshness stamps → Model C hold adapter against the mock partner.
  Issuer keys are local (gitignored) and Play Integrity is a sandbox-only stub, both behind
  interfaces; Cloud KMS and the real integrity check wait for Google Cloud access.
- [x] **Phase 3 — Settlement.** Claims engine (either phone, full log verification, dedupe on
  `(batch_id, entry_no)`, conflict detection, instruct capture/pay) → ledger → CLOSE with instant
  release → timed release.
- [x] **Phase 4 — Merchant sync.** Block list, 12 h sync window, per-merchant offline limits.

End of Phase 3: full Model C demo (hold → offline payment → claim → capture → release) from
simulators only.

**In parallel (whoever has the phones, week one):** two Android 12+ phones, ideally Pixels.
(1) single-use key signs once, second attempt fails; (2) send attestation chain to a backend
endpoint and parse it; (3) HCE ping-pong between the phones; (4) chunk a 3 KB payload.
Emulators have neither StrongBox nor NFC.

Ownership split: backend engineer owns platform, attestation verification, claims engine,
protocol library, test vectors. Mobile engineer owns Keystore, HCE/NFC, local storage, UI.

## Open questions

- Capture timing (per claim vs per batch), hold safety margin, batch rotation threshold.
- Which partners offer a hold API (start with wallets/MFBs: OPay, PalmPay, Moniepoint, Kuda);
  Access Bank sandbox vs mock for the demo.
- Nigerian counsel: licensing position; whether holds survive freezes/court orders.
- Partner pricing: 1.5% vs flat fee.

## Repository layout and commands

| Module | What | Ships? |
|---|---|---|
| `protocol/` | Messages, CBOR, signatures, verifiers, NFC codec | Yes: backend + Android SDKs |
| `phone-core/` | `CustomerWallet`, `MerchantTerminal`, `CardService`, `ReaderSession`; Keystore, storage, HTTP and clock behind interfaces | Yes: wrapped by the Android SDKs from Kotlin |
| `simulator/` | Software keys, stores with crash injection, `FakePlatform`, `HttpPlatform` (real-platform client), `NfcLink`, scenarios, CLI | No: dev tool |
| `platform/` | The backend: Spring Boot 4.1, Java 21, Postgres + Flyway. Issuing API (docs/api.md), attestation, hold adapter | Backend only |
| `mock-partner/` | A stand-in bank: holds over HTTP (JSON), in memory | No: dev tool |

Shipped modules: Java 11 API (compiler-enforced), no external runtime dependencies
(`checkNoRuntimeDependencies`, part of `check`). Backend modules may use Java 21 and libraries,
but are never a dependency of a shipped module.

```bash
colima start                              # needed by platform tests (Testcontainers Postgres)
gradle check                              # all tests + dependency checks
gradle :simulator:run --args=demo         # narrated Model C payment (in-memory fake platform)
gradle :simulator:run --args="demo --live"  # same story against a running platform (8080) + mock bank (8081)
gradle :simulator:run --args=scenarios    # every end-to-end and fault scenario
gradle :protocol:generateVectors          # only when the protocol changes on purpose
```

Platform tests use Testcontainers on **Colima** (not Docker Desktop); the build points
Testcontainers at `~/.colima/default/docker.sock`. Running the platform itself locally needs a
`offgridtap` database on the local Postgres and the mock bank on port 8081 (see
`platform/src/main/resources/application.yml`, sandbox defaults). Issuer keys are created on
first run under `platform/secrets/` (gitignored).

**Shared secrets (stopgap for the missing back office; fail closed).** Pick two random strings of
16+ characters, keep them out of git, and pass them on every run:
- Platform: `--offgridtap.admin-token=<A>` (guards `/v1/admin/**`; unset = admin routes off) and
  `--offgridtap.partner-token=<P>` (sent to the mock bank).
- Mock bank: `--mockpartner.token=<P>` (guards every route; unset = bank refuses everything).
- Simulator / dev clients: `export OFFGRIDTAP_ADMINTOKEN=<A> MOCKPARTNER_TOKEN=<P>`.
Tests generate their own per run (`PlatformTestSupport`).

`FakePlatform` is an in-memory stand-in with no real settlement logic, kept for fast scenarios;
real settlement lives in `platform/` and is exercised by `sim demo --live` and `LiveDemoTest`. Use the installed `gradle`: the wrapper's first download times out on slow networks.

## Workflow

Track work in `tasks/todo.md` with checkable items; confirm the plan before building.
