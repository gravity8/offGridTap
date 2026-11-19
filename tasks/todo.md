# Phase 3 — Settlement (approved 2026-11-18; on `phase-3/settlement`)

Goal: money moves. Claims from either phone are re-verified and captured from the hold, the
merchant is paid, CLOSE and timed release return the rest, and a double-entry ledger records
only what the bank confirmed.

**Done when** `sim demo` runs hold → offline payment → claim → capture → payout → CLOSE →
release against the real platform and mock bank, **and** these tests pass:
- the bank is down during capture (money is delayed, never lost; capture completes after);
- the same claim is uploaded from both phones at the same moment (paid once);
- a conflict injected at an **earlier** position than the claimed entry is detected;
- a claim arrives after CLOSE;
- a late claim arrives after a timed release (paid from reserve, customer receivable recorded);
- a claim arrives after 7 days (manual review, customer not charged automatically);
- **invariants**, checked after every test: for every batch, captured ≤ L; every ledger
  transaction balances.

## Decisions (agreed 2026-11-18)
- **Capture per claim by default; once-at-close as a per-partner option.**
  - The adapter defines a **partial-capture contract**: "capture X, keep the rest of the hold."
    Some banks' lien APIs release the remainder on capture, so this is the first question for
    every real partner.
  - Once-at-close conflicts with "sync, don't close": merchants would wait until the customer
    happens to close. For such partners the platform asks the phone to **CLOSE and re-arm at
    every sync**. Documented in the adapter now; built when such a partner exists.
- **Ledger: Postgres, double-entry.**
  - Journal is **append-only**: no UPDATE or DELETE (enforced by a trigger); corrections are
    new reversing entries.
  - Every transaction **balances** (debits = credits, integer kobo), checked in the same
    database transaction that writes it (deferred constraint trigger).
  - Accounts: customer hold per batch, partner settlement, merchant payable, loss reserve,
    customer receivable.
  - **Record what the bank confirmed, not what we asked for.** A capture becomes a ledger
    entry only when the bank confirms it; until then it is a pending job.

## Claims
- **Store every entry seen in any upload**, keyed by `(batch_id, entry_no)` with its body
  hash, and compare at every position, not just the claimed one. Unique constraint plus
  insert-or-compare also settles the race between simultaneous uploads.
- **Conflict rule (deterministic):** the first history the platform saw is captured from the
  hold; a conflicting history is paid from the loss reserve; the device is blocked.
- **Claim state machine:** validated → capture pending → captured → payout pending → paid,
  with **payout failed** as its own branch, so a failed payout never looks like a paid
  merchant. Capture and payout are separate steps even where the mock does both.
- **Full re-verification** of every upload (signatures, chain, totals, cap, acceptance key):
  nothing the phone computed is trusted.

## Capture queue
- **Postgres job table**, workers take jobs with `FOR UPDATE SKIP LOCKED`; no broker.
- Idempotency key per capture: `(batch_id, entry_no)`.
- On timeout, **ask the bank for the status before retrying** (same lesson as hold placement).
- Exponential backoff, a **dead-letter** state, and an **alert when a capture is still pending
  close to its hold's expiry** (that is how an outage becomes a real loss).

## CLOSE and release
- CLOSE releases **L − T** (room never used), at once. The rest stays: accepted entries until
  captured; pending or voided entries until claimed or the claim window ends. **After CLOSE the
  remaining hold = T − captured.** Written down and tested (off-by-one-entry bugs hide here).
- **Timed release** (phone lost/away): block the batch, wait 48 h after the last stamp + 12 h,
  release hold minus claims received.
- **Late claim after timed release:** paid from the reserve; a **customer receivable** is
  recorded. Collection belongs to the partner under the partner agreement (Model C has no
  Mono mandate) and is **explicitly out of scope** for Phase 3.

## Claim window, voids, review
- 7-day claim window by backend receive time; afterwards unclaimed amounts are released and
  never charged; a late genuine claim goes to review.
- Voided-entry rules from `docs/protocol.md` (review; auto-pay and flag the customer when its
  own upload holds a valid acceptance for an entry it voided; void-rate alert).
- **Review cases:** a table with OPEN / APPROVED / REJECTED and an admin endpoint to resolve
  them. No UI.

## Reconciliation
- Mock bank gains: list holds and captures, partial capture, idempotency keys on capture,
  simulated payout failures, outage switches per operation.
- A scheduled job compares the bank's view with the ledger: retries failed releases (the
  Phase 2 gap) and alerts on any mismatch.

## Order (each step tested before the next)
1. [x] **Phase 2 gaps first** (done 2026-11-18):
   - [x] Challenge **before** keys: `Platform.challenge()`; `SingleUseKeys.create(alias, n,
     challenge)` returns each key with its attestation chain; `Platform.requestBatch(challenge,
     amount, keys)` sends the chains; `CustomerWallet.refill(platform, amount, n)` follows that
     order. `FakePlatform.forCustomer(ref)` replaces the dropped customer argument.
   - [x] `DeviceRequest` test vectors: `messages.json` `device_request` (signed by a new
     `device` test key; existing keys unchanged) and one invalid case (payload not a map).
   - [x] Nonce cleanup: `Nonces.deleteExpired()` every 10 minutes; tested.
   - Verified: `gradle check` 214 tests (protocol 156, simulator 15, platform 43), 14 scenarios.
2. [x] **Ledger schema and claim state machine** (done 2026-11-18; migration `V2`):
   - [x] Journal (`ledger_transactions` + `ledger_lines`), append-only by trigger (UPDATE,
     DELETE, TRUNCATE refused), balanced by a deferred constraint trigger at commit; one posting
     per reference (idempotent). `Ledger.post` / `move` / `balance`.
   - [x] Accounts: `CUSTOMER_HOLD` (per batch), `PARTNER_SETTLEMENT`, `MERCHANT_PAYABLE`,
     `LOSS_RESERVE`, `CUSTOMER_RECEIVABLE`. Positive = debit; each posting moves money.
   - [x] `claims` keyed by (batch, entry, history: a conflicting history gets its own row),
     `paid_from` HOLD | RESERVE. Transitions enforced in Postgres and Java, compare-and-set,
     every change in append-only `claim_events`. Money facts immutable. Added `CAPTURE_DEAD`
     (dead letter) and `REVIEW` / `REJECTED` states.
   - [x] `Invariants`: every transaction balances; captured ≤ L per batch; no hold below zero.
   - Found by the tests: the immutability check sat after the "state unchanged" shortcut, so
     `UPDATE claims SET amount = …` would have passed. Fixed.
   - Verified: `gradle check` 224 tests (protocol 156, simulator 15, platform 53).
3. [x] **Claims engine** (done 2026-11-18; migration `V3`):
   - [x] `LogChecks` (checks 4–10) extracted from `MerchantVerifier` into `protocol`; the
     merchant phone and the backend now run the same code. All protocol tests and vectors
     unchanged.
   - [x] `POST /v1/logs` (customer, `DeviceRequest` endpoint 4 `UPLOAD_LOG`, own batch only) and
     `POST /v1/claims` (merchant, unsigned: acceptances are self-proving).
   - [x] Certificate must equal the issued bytes; full log re-verified; acceptance signed by a
     registered, unrevoked POS key (`merchants` registry, filled by the sandbox admin call);
     revoked key → REVIEW.
   - [x] Every entry stored in `log_entries` by (batch, position, body hash); lineage rule
     (first seen = history 1 = hold; anything else = reserve); conflicts recorded, batch
     BLOCKED, device blocked.
   - [x] Claims insert-or-nothing: duplicates and races make one claim.
   - [x] `HttpPlatform.uploadLog` / `uploadClaims`; `CustomerWallet.logBundle()`,
     `MerchantTerminal.claims()`; `DoubleSigningKeys` public in the simulator.
   - [x] Tests: `ClaimsIntegrationTest` (8), shared `PlatformTestSupport` with one Postgres
     container for the whole run (per-class containers broke the cached Spring context).
   - Verified: `gradle check` 232 tests (protocol 156, simulator 15, platform 61), 14 scenarios.
   - Not yet: voided-entry rules and the claim window (step 6); claims stay VALIDATED until the
     capture queue exists (step 4).
4. [x] **Capture queue + partner adapter** (done 2026-11-18; migration `V4`):
   - [x] `HoldAdapter`: `capture` (partial: rest of the hold stays), `captureStatus`, `payout`,
     `payoutStatus`; partial-capture contract and once-at-close note documented on the interface.
   - [x] Mock bank: capture and payout split, idempotent by our IDs, status lookups, per-operation
     outage and "did it, answer lost" switches, invalid-account payouts fail, a reserve account
     with a standing hold (`HOLD-RESERVE`).
   - [x] `settlement_jobs` + `SettlementWorker`: `FOR UPDATE SKIP LOCKED`, one transaction per
     job, status-before-retry, exponential backoff, dead letter (`CAPTURE_DEAD` /
     `PAYOUT_STUCK`), `HOLD_EXPIRY_RISK` alert. `alerts` table (recorded + logged).
   - [x] Ledger postings only on bank confirmation: `HOLD_PLACED` (with the batch row, one DB
     transaction), `CAPTURE` (hold or reserve → merchant payable), `PAYOUT` (merchant payable →
     partner). Failed payout posts nothing; money stays in merchant payable.
   - [x] Validated claims are queued for capture in the same transaction that creates them.
   - Found and fixed: every SQL time parameter used `java.sql.Timestamp`, sent without a zone,
     so times shifted by the JVM's UTC offset (it also affected Phase 2's nonce expiry). Now
     `Times.sql` (UTC `OffsetDateTime`); job due times use the application clock; platform tests
     run in `Africa/Lagos` so it can't hide on a UTC machine.
   - Verified: `gradle check` 240 tests (protocol 156, simulator 15, platform 69: 8 new
     settlement tests), 14 scenarios.
5. [x] **CLOSE** (done 2026-11-18; migration `V5`):
   - [x] Releases idempotent at the bank (`releaseId`) with a status lookup; Phase 2's
     release-on-failure uses it too.
   - [x] A log ending in CLOSE on the first history closes an OPEN batch (`closed_total`,
     `closed_at`) and queues `hold_releases` for L − T; blocked batches and repeat CLOSEs release
     nothing. Worker posts `RELEASE` (hold → partner) only on bank confirmation; backoff, dead
     letter, `RELEASE_DEAD` alert.
   - [x] Tests (`CloseIntegrationTest`, 6): L − T released while T stays held; remaining hold =
     T − captured with a pending entry; CLOSE twice releases once; lost release answer releases
     once; re-arm after close; blocked batch releases nothing.
   - Learned: the customer's CLOSE upload carries its acceptances, so the claim is usually
     already delivered; a merchant's claim after CLOSE is then a duplicate. A claim for an
     entry the CLOSE voided needs the review rule (step 6).
   - Verified: `gradle check` 246 tests (protocol 156, simulator 15, platform 75), 14 scenarios.
6. [x] **Claim window, voided entries, review cases** (done 2026-11-18; migration `V6`):
   - [x] `voided_entries` from first-history void lists. Merchant claim on a voided entry →
     `REVIEW` (`VOIDED`); customer's own upload with the acceptance → paid + `customer_flags`
     (`VOIDED_BUT_ACCEPTED`). Void after the claim → `VOIDED_AFTER_CLAIM`; `VOID_RATE` at
     `void-alert-threshold` (3) voids per customer in 30 days.
   - [x] Claim window = 7 days after `min(closed_at, expires_at)`, platform clock. Late claim →
     `REVIEW` (`LATE`), paid from the reserve if approved (customer never charged: no receivable,
     unlike the timed release in step 7).
   - [x] `review_cases` (OPEN/APPROVED/REJECTED), one per `REVIEW` claim incl. `REVOKED_POS`;
     `Reviews.resolve`; sandbox-only `POST /v1/admin/reviews/{caseId}`; a decision is final.
   - [x] Worker `closeWindows`: releases held − releases in flight (pending or dead) − uncaptured
     first-history claims as a `WINDOW` release; marks `window_closed_at`; OPEN → CLOSED;
     `HELD_AFTER_WINDOW` alert if money stays for claims in flight. Blocked batches skipped
     (step 7).
   - [x] Tests (`WindowAndReviewIntegrationTest`, 7). Tests end the window by moving the batch's
     `expires_at` 8 days back rather than swapping the platform clock in a shared Spring context.
   - Found and fixed: `listOfRows` returns `java.sql.Timestamp` for `TIMESTAMPTZ`; the engine now
     asks Postgres for epoch seconds instead of casting.
   - Known limit: money kept at window end for a claim later rejected or dead stays held until
     the bank hold expires (alert raised; reconciliation in step 8 can pick it up).
   - Verified: `gradle check` 253 tests (protocol 156, simulator 15, platform 82), 14 scenarios.
7. [x] **Timed release** (done 2026-11-18; migration `V7`):
   - [x] `batches.last_stamp_at` (set at issue and on every refresh, only while OPEN),
     `release_requested_at`, `timed_release_at`; `customer_receivables`.
   - [x] `POST /v1/batches/release` `{0: partner token}`: blocks the customer's open batch,
     idempotent, answers batch ID and due time (last stamp + 60 h).
   - [x] Worker `runTimedReleases`: blocked batches (requested or conflict) 60 h after the last
     stamp; same remainder rule as the window (shared `releaseRemainder`), `TIMED` release,
     `HELD_AFTER_TIMED` alert.
   - [x] Later first-history claims: reserve + receivable row; ledger `RECEIVABLE` (partner
     settlement → customer receivable) when the reserve capture is confirmed. The reserve account
     keeps mirroring the bank. Late (after-window) claims stay review-only, no receivable.
   - [x] Uploads now take the batch row lock (`FOR NO KEY UPDATE`), as do the window and
     timed-release jobs, so a claim can't land between "count what's owed" and "release".
   - [x] Tests (`TimedReleaseIntegrationTest`, 5). Time is passed to the worker; no clock swap.
   - Verified: `gradle check` 258 tests (protocol 156, simulator 15, platform 87), 14 scenarios.
   - Not done: merchants learn of the block only at Phase 4 (block list in merchant sync);
     until then the 48 h stamp limit is what stops offline use. Race between upload and release
     jobs is prevented by the lock but not race-tested.
8. [x] **Reconciliation + live demo** (done 2026-11-19; no migration):
   - [x] Adapter `holdsPlacedBefore`; mock bank `GET /holds?placedBefore=` and `placedAt` on holds;
     `MockBankClient.placeHold`.
   - [x] `Reconciliation` (hourly, worker-gated): orphan holds released (`orphan-<ref>`, 1 h
     grace, the Phase 2 gap); dead-by-outage releases requeued; bank vs ledger per batch
     (amount, captured, released), `RECON_MISMATCH` alert, no auto-correction; batches with work
     in flight skipped.
   - [x] `sim demo --live [--platform URL] [--bank URL]` (`LiveDemo`): hold → offline payment →
     claim → capture → payout → CLOSE → release over HTTP against the real platform + mock bank.
   - [x] Tests: `ReconciliationIntegrationTest` (3), `LiveDemoTest` (runs the live demo against
     the Testcontainers platform; a test thread plays the scheduled worker).
   - Not run: the live demo against a locally started platform. The local Postgres asks for a
     password, which I did not enter. To run it: create the `offgridtap` database, start the mock
     bank on 8081 and the platform on 8080, then `gradle :simulator:run --args="demo --live"`.
   - Verified: `gradle check` 262 tests (protocol 156, simulator 15, platform 91), 14 scenarios,
     offline `sim demo`.

## Phase 3 done criteria (all passing)
| Criterion | Test |
|---|---|
| Bank down during capture | `SettlementIntegrationTest.bankDownDuringCaptureDelaysButDoesNotLose` |
| Same claim from both phones at once | `ClaimsIntegrationTest.simultaneousUploadsOfTheSameClaimMakeExactlyOne` |
| Conflict at an earlier position | `ClaimsIntegrationTest.conflictAtAnEarlierUnclaimedPositionIsDetected` |
| Claim after CLOSE | `CloseIntegrationTest.closeReleasesUnusedRoomAndTStaysHeldUntilCaptured` (merchant upload after CLOSE: duplicate, paid once) |
| Late claim after timed release | `TimedReleaseIntegrationTest.lateClaimAfterTimedReleaseIsPaidFromTheReserveAndRecordedAsOwed` |
| Claim after 7 days | `WindowAndReviewIntegrationTest.windowReleasesUnclaimedMoneyAndALateClaimIsReviewedAndPaidFromTheReserve` |
| Invariants: captured ≤ L, every transaction balances, hold ≥ 0 | `LedgerAndClaimsTest` + `invariants.violations()` after every settlement test |
| Full Model C demo from simulators | `LiveDemoTest` (`sim demo --live`) |

## Out of scope
- Collecting customer receivables (partner's job under the partner agreement).
- Once-at-close partners (documented in the adapter, built when one exists).
- Alert delivery (alerts are recorded and logged as codes; paging/notifications later).

# Phase 2 — Issuing (approved 2026-11-17, local keys + integrity stub; built on `phase-2/issuing`)

Goal: the real OffGridTap backend issues Model C batches. A phone proves its keys are genuine
single-use hardware keys, the partner places a hold, and only then does the platform certify
the batch and keep it fresh with stamps.

**Done when:** the simulator's customer phone gets its batch, stamps and trusted keys from the
running platform over HTTP (instead of `FakePlatform`), backed by a hold placed at a mock partner
over HTTP, then pays a simulator merchant offline and is accepted. Every rule below has a test.
Settlement (claims, capture, ledger, timed release) stays in Phase 3.

## Stack
- **`platform/`**: Spring Boot 4.1.2, Java 21 (backend only; never a dependency of the shipped
  modules). Depends on `protocol`.
- **Postgres** with Flyway migrations. Tests use Testcontainers (`postgres:16`) on **Colima**
  (`colima start` first; `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock`,
  `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`).
- **API bodies are deterministic CBOR** (`application/cbor`), using our own codec. The phone side
  stays free of JSON libraries and every request is a signed envelope.
- **`mock-partner/`**: a small separate Spring Boot app playing the bank (hold place, check,
  capture, release), so the adapter is tested over real HTTP, including partner downtime.

## Rules this phase enforces
- **Certify only after the partner confirms the hold.** Hold refused or timed out → no
  certificate. Certificate fails → release the hold.
- **Hold expiry ≥ batch expiry (7 d) + claim window (7 d) + margin.** I'll use a 2-day margin;
  it's still an open question in the design.
- **One open batch per customer**, enforced by a database constraint. Tier B gets half the
  limit.
- **Retries never create two holds.** Each batch request carries a client request ID
  (idempotency key).
- **Device-signed requests.** At enrolment the phone creates an attested device key (not
  single-use). Every later request is signed with it and carries a server nonce, used once and
  valid for 5 minutes, so requests can't be forged or replayed.
- **Attestation policy:** the chain verifies to Google's root and isn't revoked; the challenge
  matches; StrongBox (Tier A) or TEE (Tier B); usage limit 1 and per-use device PIN or strong
  biometric are both **hardware-enforced**; verified boot on and bootloader locked; app package
  and signing certificate match. Uses Google's `keyattestation` 0.4, behind our own interface.
- **Simulator mode is sandbox-only.** Software keys have no attestation, so the sandbox can be
  set to accept them for the simulator. The production configuration refuses it, and sandbox
  and production use different issuer keys.
- **Issuer keys:** three keys (batch, stamp, merchant) behind an `IssuerKeys` interface. For
  now they're local P-256 keys in a **gitignored** file, created on first run. A Cloud KMS
  implementation (`EC_SIGN_P256_SHA256`) comes later, once Google Cloud access is available.
  Never committed.
- **Play Integrity, deferred safely:**
  - An `IntegrityVerifier` interface, already called by enrolment and by every batch request
    and stamp refresh. Adding the real Google check later is one new class, with no change to
    the flow.
  - The stub returns "passed" **only in sandbox**. It sits in the same startup guard as the
    attestation bypass: the platform **refuses to start** if the stub (or the simulator
    attestation mode) is active while production issuer keys are loaded.
  - Each enrolment stores its **verdict source** (`STUB` for now). When the real check
    arrives, devices that enrolled without it are found by that column and must re-verify at
    their next refresh.
- **Stamps:** the phone asks; the platform re-checks the hold with the partner first and
  refuses if it lapsed.

## API (v1)
- `POST /v1/challenge` → nonce
- `POST /v1/devices` → enrol: device key attestation + partner customer token → device ID
- `POST /v1/batches` → device-signed: n keys + attestations + amount + request ID → certificate,
  stamp, trusted keys
- `POST /v1/batches/{id}/stamp` → device-signed → new stamp
- `GET /v1/keys` → trusted-key list (public keys only)
- `POST /v1/admin/merchants` → sandbox only: issue a merchant credential, so the simulator's
  merchant can trust the real keys (real merchant onboarding is Phase 4)

## Tasks
- [x] Modules `platform` and `mock-partner`; Testcontainers on Colima working in `gradle check`
- [x] Schema + migrations: customers, devices (with verdict sources), nonces, batches (one open
      per customer, unique index), batch_requests (idempotency)
- [x] `IssuerKeys` (local, gitignored, owner-only file) + `GET /v1/keys`
- [x] `IntegrityVerifier` interface + sandbox-only stub; verdict source stored per enrolment
- [x] Startup guard: refuse to start with the integrity stub or simulator attestation mode
      while production issuer keys are loaded (tested both ways)
- [x] Nonces and device-signed request verification (`DeviceRequest`, message type 7, added to
      protocol + CDDL)
- [x] Attestation verifier + policy. Changed from the plan: Google's library ships no usable
      sample chains for our properties, so the tests build their own chains (`TestChains`)
      signed by a test root and run them through the real verifier
- [x] Enrolment (proof of possession of the device key)
- [x] `HoldAdapter` interface + HTTP client; mock partner app
- [x] Batch issuance with idempotency, one-open-batch rule, hold-then-certify, release on failure
- [x] Stamp endpoint (`POST /v1/batches/stamp`, batch ID in the signed payload)
- [x] Simulator: `HttpPlatform` + `MockBankClient`; end-to-end payment against the running
      platform and mock partner (`phoneWithAPlatformBatchPaysAMerchantOffline`)
- [x] Threat-model rows for P2 updated with their tests

## Review (2026-11-18)

**Built:** `platform` (Spring Boot 4.1.2, Java 21, Postgres/Flyway): challenge, keys, enrolment,
batch issuance, stamp refresh, sandbox merchant credentials; attestation (Google
`keyattestation` 0.4 for chain + revocation, our `AttestationPolicy` for the rules); local
issuer keys; integrity stub with startup guard; HTTP hold adapter. `mock-partner` bank.
`DeviceRequest` in `protocol`. `HttpPlatform` and `MockBankClient` in `simulator`. API spec in
`docs/api.md`.

**Verified:** `gradle check` — protocol 156, simulator 15, platform 42 (11 policy, 11 real
verifier on generated chains, 4 startup guard, 2 issuer keys, 14 integration incl. end-to-end
payment); 0 failed, 0 skipped. Integration tests run real Postgres 16 in Colima.

**Not done / not verified:**
- **Real attestation over HTTP** isn't tested end to end: the integration tests run in
  SIMULATOR mode. The real verifier is tested directly on generated chains, but never with a
  chain from a real phone. That needs the real-phone experiments.
- **Google's revocation list** is fetched live in REQUIRED mode; never exercised in tests (the
  tests inject the list).
- ~~**phone-core `Platform` interface** creates keys before asking for a challenge~~ — fixed in
  Phase 3 step 1.
- **Hold release on failure** is best effort; a hold we fail to release isn't tracked yet
  (reconciliation is Phase 3).
- ~~**Nonces table** is never pruned~~ — cleanup job added in Phase 3 step 1.
- **mock-partner** has no tests of its own (exercised through the platform tests).
- **Not committed.**

## Deferred
- Cloud KMS and real Play Integrity: when Google Cloud access is available. Use Application
  Default Credentials then, never service-account key files.
- Merchant sync, block list, limits: Phase 4. Claims and settlement: Phase 3.
- Load test: after Phase 3.

# Phase 1 — Phone simulator (approved 2026-11-17; built on branch `phase-1/phone-simulator`)

Goal: software customer and merchant phones that run the whole Model C flow end to end with no
real phone and no backend yet, built so the same logic becomes the core of the Android SDKs.

**Done when:** `sim demo` runs hold → offline ₦4,000 tap (two taps over simulated APDUs) →
reconnect → claim → CLOSE → ₦6,000 released; fault-injection tests prove a signed entry is never
lost or re-signed, at every crash point and NFC drop point.

## Shape

Two new Gradle modules, both Java 11, no runtime dependencies besides `protocol`:

- **`phone-core`** — the phone logic, with every platform dependency behind an interface:
  - `CustomerWallet`: batch + log state, room, next entry, void list, PENDING → ACCEPTED,
    tap-1 handling, sign-and-save under one lock, tap-2 bundle, acceptance check, CLOSE.
  - `MerchantTerminal`: issue requests, request state, run `MerchantVerifier`, sign
    acceptances, window totals, idempotent re-send, claims queue.
  - `CardService` / `ReaderSession`: the APDU state machines (SELECT / PUT / GET) around them.
  - Interfaces: `SingleUseKeys` (Keystore later), `WalletStore` / `TerminalStore` (Room later),
    `Platform` (HTTP later), `Clock` (elapsedRealtime + boot count later).
  - The Android SDKs wrap this module from Kotlin instead of re-implementing it, so the logic
    exists once. (Mobile engineer still owns Keystore, HCE, storage and UI.)
- **`simulator`** — software implementations + CLI:
  - `SoftwareKeys`: single-use enforced in software (refuses a second signature).
  - In-memory and file-backed stores, with crash injection.
  - `FakePlatform`: in-process stand-in for Phase 2/3 — issuer keys (three purposes), Model C
    batch with a mock hold, stamps, merchant credentials, claim inbox. No settlement logic:
    that is Phase 3 and replaces this.
  - `NfcLink`: passes APDUs between `ReaderSession` and `CardService`, with fault injection
    (field drops after chunk k, lost answers).
  - CLI: `sim demo` (narrated Model C flow) and `sim scenarios` (runs the fault suites).

## Tasks
- [x] Gradle modules `phone-core` and `simulator`; shared rules moved to the root
      `build.gradle.kts`; dependency check covers `protocol` and `phone-core` (proven to fail
      when a library is added)
- [x] Interfaces: `SingleUseKeys`, `Signer`, `BlobStore` (one snapshot store instead of separate
      wallet/terminal stores), `Platform`, `Clock`
- [x] `CustomerWallet` (room, void list, PENDING/ACCEPTED/VOIDED, close, upload, rollback-safe)
- [x] `MerchantTerminal` (requests, window total, re-send, claims outbox)
- [x] `CardService` / `ReaderSession` over `Apdu` + `Chunks`, two-tap flow
- [x] `SoftwareKeys`, memory/file/crashing stores, `FakePlatform`, `NfcLink`, `World` clock
- [x] Fault suites: NFC drop and lost answer at every exchange of both taps; lost acceptance →
      re-send → stored acceptance; crash during each save; two threads approving; rollback;
      broken-hardware conflict
- [x] `sim demo` and `sim scenarios` (14 scenarios)
- [x] Threat model rows for P1 updated with their tests

## Review (2026-11-17)

**Built:** `phone-core` (customer wallet, merchant terminal, card and reader state machines) and
`simulator` (software keys, stores with crash injection, fake platform + partner, NFC link with
fault injection, 14 scenarios, CLI). `sim demo` reproduces the design doc's worked example:
₦15,000 → ₦10,000 held → ₦4,000 paid offline → ₦11,000 balance, ₦6,000 held → CLOSE → ₦11,000
available.

**Verified:** `gradle check` — protocol 156 tests, simulator 15 (14 scenarios + file-store
restart), 0 failed, 0 skipped; dependency checks pass.

**Changed from the plan:**
- One `BlobStore` snapshot interface instead of separate wallet and terminal stores.
- No separate "about to sign" record: it can't recover a lost signature either. A crash between
  signing and saving makes the batch BROKEN (timed release); nothing was sent. Written into
  `docs/protocol.md`.
- `phone-core` has no unit tests of its own; it is tested end to end through the simulator
  scenarios. Worth adding focused unit tests before the SDK team builds on it.

**Found while testing:** if only the answer to the final acceptance PUT is lost, the customer
already holds the acceptance and a retry finds nothing waiting. Correct behaviour; the first
scenario draft expected a re-send. Spec now says so.

**Not done / not verified:**
- Nothing has run on Android.
- `FakePlatform` checks signatures and dedupes claims only; real settlement is Phase 3.
- The conflict scenario stops at "flagged"; paying the second merchant from the reserve and
  blocking the device are Phase 3.
- A BROKEN wallet has no way back to NONE yet (needs the platform's timed release, Phase 3).
- Not committed.

## Deferred
- Load test (50,000 phones reconnecting): needs the real backend — Phase 2/3.
- Real attestation, Play Integrity, HTTP, pinning: Phase 2 and SDK.

# Phase 0 — Protocol contract

Goal: one Java library (`protocol`) that encodes, hashes, signs and verifies every OffGridTap
message in deterministic CBOR, plus test vectors any other implementation must reproduce byte
for byte. Android-compatible (Java 11, no JDK 17+ APIs, no frameworks).

**Done when:** every message type round-trips through the strict decoder; the 12 merchant checks
pass on valid logs and decline every case in "Protocol tests" (Final Solution Design p. 43);
test vectors are committed and a test regenerates them identically.

## Decide first (blocks the spec)
- [x] Build tool: Gradle
- [x] Signature format on the wire: raw 64-byte `r||s` (encoding rule 4 in CLAUDE.md)
- [x] Certificate field: `model`, values A, B, C (only C implemented for now)
- [x] CBOR: in-house encoder + strict decoder for the subset (encoding rule 3)

## 1. Spec — `docs/protocol.md`
- [x] CDDL schema + integer key table for each message: BatchCertificate, FreshnessStamp,
      PaymentRequest, LogEntry (PAY/CLOSE), AcceptanceRecord, MerchantCredential
      (`docs/cddl/offgridtap.cddl`) — reviewed and approved
- [x] FreshnessStamp contents: batch_id, stamped_at, issuer_key_id
- [x] What is signed: the exact received bytes of the message body
- [x] Hash rules: SHA-256 over stored envelope bytes
- [x] Two-tap NFC exchange — in protocol.md, with customer acceptance verification and
      merchant request rules; no session encryption in v1 (decided, reason recorded)
- [x] Chunk framing over APDUs — "NFC transport" in protocol.md: AID, SELECT/PUT/GET, kind and
      last flag in P1, index in P2, status words, 16 KiB cap, idempotent retries

## 2. Library — `protocol/`
- [x] Deterministic CBOR encoder + strict decoder for the subset only (uint, bstr, array,
      int-keyed map); reject wrong key order, long-form ints, indefinite lengths, floats,
      text, tags, duplicate keys — 46 tests pass (`cbor/CborTest`). Extra-field rejection
      belongs to the message layer (next item).
- [x] Message types with encode/decode; decoded messages keep their original bytes
      (`message/*`: certificate, stamp, credential, request, entry, acceptance, bundles;
      nested envelopes carried as bstr — CDDL updated)
- [x] Sign/verify (P-256, `SHA256withECDSA`) with raw `r||s` ↔ DER conversion at the
      `java.security` boundary; hashing helpers over stored bytes (`crypto/P256`; public keys
      checked on-curve)
- [x] The 12 merchant checks + request rules as a pure function returning accept, re-send, or
      a specific decline reason (`verify/MerchantVerifier`; no I/O, clock passed in)
- [x] Customer checks: tap-1 request, acceptance record (`verify/CustomerVerifier`)
- [x] Chunk / reassemble codec and APDU codec (`nfc/Apdu`, `nfc/Chunks`; `NfcTransportTest` 22,
      `NfcEndToEndTest`: real bundle over GET chunks, verified, acceptance back over PUT)

## 3. Tests and vectors
- [x] Unit tests per message: round trips keep exact bytes (`MessagesTest`, 16 tests)
- [x] Broken inputs rejected: unit tests plus committed vectors (`cbor.json` 20 invalid,
      `invalid-messages.json` 12)
- [x] One negative test per "merchant must decline" case, each asserting the exact reason
      (`MerchantVerifierTest` 36, `CustomerVerifierTest` 16)
- [x] Vector generator with fixed keys → `test-vectors/*.json` (`gradle :protocol:generateVectors`);
      `VectorsTest` replays the committed files. Changed from the plan: ECDSA signatures are
      randomized, so regenerating can't reproduce envelopes byte for byte. Instead the test
      rebuilds every body from its fields and checks exact bytes, verifies every signature and
      hash, and replays every verdict. Byte-identical regeneration would need RFC 6979
      deterministic signing in the generator — not worth it unless the SDK team asks.

## 4. Security checklist for Phase 0 (from `docs/threat-model.md`)
- [x] Trusted-key list type: key ID → public key, purpose (batch / stamp / merchant), revoked
      (`crypto/TrustedKeys`)
- [x] Key lookup refuses wrong purpose, revoked and unknown keys (`SignedTest`); the verifier
      must use it for every OffGridTap signature
- [x] Merchant check 11 test: entry amount ≠ requested amount is declined ("what you see is
      what you sign")
- [x] Build check: `protocol` has no runtime dependencies (`checkNoRuntimeDependencies`, part
      of `gradle check`)
- [x] No logging anywhere in `protocol` (it returns decline reasons; callers decide what to log)
      — checked by grep on 2026-11-17; not enforced by the build
- [x] Low-S: signing helper normalizes `s`; decoder rejects high-S and `r`/`s` outside
      `[1, n−1]`; tested with a real signature and its `(r, n−s)` twin (`P256Test`, `SignedTest`)
- [x] Customer-side acceptance verification function + tests (wrong key, wrong hash, wrong IDs)
- [x] Merchant request rules: open request, one entry per request, idempotent re-send returns
      stored acceptance without double-counting (even with full window or stale stamp)
- [x] Check 4: PAY at entry n declined
- [x] Tap-1 check: credential lifetime > 30 days rejected at decode; expired credential declined
- [x] Trusted-time helper: `now` from last-sync server time + monotonic delta; none after reboot
      (boot count) (`verify/TrustedTime`)
- [x] Sandbox key list cannot verify production objects, and the reverse (`SignedTest`)

Later phases' security items live in `docs/threat-model.md` with their phase tag; pull them into
this file when that phase starts.

## Review (2026-11-17)

**Built:** the `protocol` Java library — deterministic CBOR subset, low-S P-256 signing and
verification, trusted-key list, six message types and the two NFC payloads, the merchant
verifier (12 checks + request rules), the customer checks (tap 1, acceptance), trusted time,
and the NFC APDU and chunk codec. Spec in `docs/protocol.md` and `docs/cddl/offgridtap.cddl`;
threats in `docs/threat-model.md`; vectors in `test-vectors/`.

**Verified:** `gradle :protocol:check` — 156 tests, 0 failed, 0 skipped; no runtime dependencies.

**Not done / not verified:**
- Nothing has run on Android yet. Java 11 API level is enforced by the compiler, but Android's
  API 31 surface differs slightly; the first SDK build is the real check.
- Vectors are not byte-reproducible on regeneration (randomized ECDSA; see above).
- "No logging" is a grep, not a build rule.
- Backend settlement checks (dedupe by body, conflicts, voided-entry rules) are specified but
  belong to Phase 3.
- No git repository yet.
