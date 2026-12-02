# OffGridTap

**Offline bank-account payments at the point of sale.** A customer's phone and a merchant's phone
exchange signed messages over NFC with **no network at all**. Money moves later, once either phone
reconnects.

OffGridTap is B2B infrastructure for banks, microfinance banks, wallets and licensed payment
providers in Nigeria. It ships three things:

- a **Customer SDK** (pays offline),
- a **Merchant acceptance SDK** (verifies offline),
- the **OffGridTap platform** (issues batches, verifies claims, instructs the partner bank).

OffGridTap never holds or moves money. The customer's own bank, MFB or wallet (the **partner**)
holds the funds and makes every payment. OffGridTap only verifies and instructs.

> **Status:** sandbox. Phases 0–4 (protocol, simulator, issuing, settlement, merchant sync) are
> built and tested. Android hardware and iPhone support are being proven on real devices
> (`flutter-bench/`, `docs/ios-profile.md`). Not production-ready: see
> [`docs/deployment-checklist.md`](docs/deployment-checklist.md).

---

## Contents

- [How it works in one picture](#how-it-works-in-one-picture)
- [Model C: the partner holds](#model-c-the-partner-holds)
- [The batch: what a phone can spend offline](#the-batch-what-a-phone-can-spend-offline)
- [An offline payment: two taps](#an-offline-payment-two-taps)
- [The 12 merchant checks](#the-12-merchant-checks)
- [Settlement: from claim to merchant payout](#settlement-from-claim-to-merchant-payout)
- [Closing and releasing a batch](#closing-and-releasing-a-batch)
- [Trust: keys and who signs what](#trust-keys-and-who-signs-what)
- [Encoding rules](#encoding-rules)
- [Repository layout](#repository-layout)
- [Getting started](#getting-started)
- [Running the sandbox with Docker](#running-the-sandbox-with-docker)
- [Platform API](#platform-api)
- [CI/CD](#cicd)
- [Security rules](#security-rules)
- [Documentation](#documentation)
- [Security](#security)
- [License](#license)

---

## How it works in one picture

Read it as a timeline. At the point of sale only NFC is active. Phones sync later, in any order.
The platform then tells the partner to capture from the hold and pay the merchant.

```mermaid
flowchart TB
    subgraph POS["At the point of sale: no network"]
        direction LR
        C["📱 Customer phone<br/>Customer SDK<br/>batch + single-use keys"]
        M["📱 Merchant phone<br/>Acceptance SDK<br/>verifies the whole log"]
        C <-- "NFC (two taps)<br/>signed entries · acceptance record" --> M
    end

    subgraph OGT["OffGridTap platform (later, when online)"]
        direction TB
        ATT["Device checks<br/>(key attestation, integrity)"]
        ISS["Batch issuer<br/>(certificates, freshness stamps)"]
        CLM["Claims engine<br/>(verify, dedupe, conflicts)"]
        ADP["Partner adapter<br/>(one per model)"]
        LED[("Ledger · block list<br/>loss reserve")]
        ATT --> ISS
        CLM --> ADP
        CLM --> LED
    end

    P["🏦 Partner<br/>bank / MFB / wallet<br/>holds · captures · pays"]
    N["NIBSS (NIP)<br/>if merchant banks elsewhere"]
    MA["Merchant's registered<br/>settlement account"]

    C -. "sync: upload log,<br/>refresh stamp" .-> OGT
    M -. "sync: upload claims,<br/>get block list + limits" .-> OGT
    ADP -- "place / check / capture / release" --> P
    P -- "same bank: book transfer" --> MA
    P -- "other bank" --> N --> MA

    R["Regulators (CBN, FCCPC, NCC)<br/>licensing and rules, not in the transaction path"]
    style R fill:none,stroke-dasharray: 5 5
    style POS fill:none
```

**Reliability means absorbing sync bursts.** After an outage, thousands of phones reconnect at once
and upload claims. The claims engine is the hot path: idempotent ingestion keyed on
`(batch_id, entry_no)`, a queue between upload and the partner's capture call, and retries that are
safe when the partner or NIBSS is down. A capture failure delays the merchant's money but never
causes a loss ("timing only").

---

## Model C: the partner holds

There are three funding models. **Only Model C is built.** The protocol is identical in all three;
it carries a `model` field from day one so A and B can be added without breaking anything.

| Model | Who backs the offline money | Status |
|---|---|---|
| **A** | OffGridTap guarantees, recovers by Mono direct debit | Later (fallback) |
| **B** | Partner lends | Later (lending banks) |
| **C** | Partner places a **hold** on the customer's own balance | **Built** |

In Model C there is no credit, no lending and nothing to recover. The customer turns on
"Keep offline money ready", picks an amount, and the partner holds it. That held money is what the
phone can spend offline.

```mermaid
sequenceDiagram
    autonumber
    participant Ph as Customer phone
    participant OGT as OffGridTap platform
    participant Bank as Partner (bank / wallet)

    Note over Ph,Bank: Setup (online)
    Ph->>OGT: POST /v1/challenge
    OGT-->>Ph: nonce
    Ph->>Ph: Create n single-use keys<br/>(attestation challenge = nonce)
    Ph->>OGT: POST /v1/batches (keys + attestation chains)
    OGT->>OGT: Verify attestation and device policy
    OGT->>Bank: Place hold (amount L, expiry ≥ batch + claim window + margin)
    alt hold refused or timeout
        Bank-->>OGT: refused
        OGT-->>Ph: error → discard keys, pay online
    else hold confirmed
        Bank-->>OGT: hold_ref
        OGT-->>Ph: Batch certificate + freshness stamp + key list
    end

    Note over Ph,Bank: Every 4 h while online
    Ph->>OGT: POST /v1/batches/stamp
    OGT->>Bank: Check hold still active
    OGT-->>Ph: New freshness stamp

    Note over Ph,Bank: After offline payments (sync, don't close)
    Ph->>OGT: POST /v1/logs (new entries)
    OGT->>Bank: Capture each claim from the hold
    OGT->>Bank: Pay merchant's registered account
    Note over Ph: Remaining room stays usable,<br/>no new hold or keys needed
```

The platform **certifies a batch only after the partner confirms the hold**. If certification
fails, the hold is released. A reconciliation job finds orphan holds (placed, but no batch behind
them) and releases them.

---

## The batch: what a phone can spend offline

A **batch** is a spending cap `L` (in kobo) plus `n` numbered, single-use EC P-256 keys, created on
the phone while it is online. One key is always kept back for `CLOSE`. Each payment is one
**entry** in the batch's log, signed by its own key and chained to the entry before it.

```mermaid
flowchart LR
    CERT["<b>Batch certificate</b><br/>batch_id · customer_ref<br/>model = C · hold_ref<br/>tier · L · n · pk1…pkn<br/>issued_at · expires_at (7 d)<br/><i>signed by OffGridTap</i>"]
    E1["<b>Entry 1</b> · PAY<br/>amount ₦500<br/>running_total ₦500<br/><i>signed by key 1</i>"]
    E2["<b>Entry 2</b> · PAY<br/>amount ₦1,200<br/>running_total ₦1,700<br/><i>signed by key 2</i>"]
    E3["<b>Entry 3</b> · PAY<br/>void_list: [ ]<br/>running_total ₦2,000<br/><i>signed by key 3</i>"]
    EN["<b>Entry n</b> · CLOSE<br/>amount 0<br/>reveals final total T<br/><i>signed by reserved key n</i>"]

    CERT -- "prev_hash" --> E1
    E1 -- "prev_hash" --> E2
    E2 -- "prev_hash" --> E3
    E3 -. "…" .-> EN
```

Rules that never bend:

- Key *j* signs only entry *j*. No gaps.
- The running total never falls and never exceeds `L`.
- Nothing follows `CLOSE`.
- A void list never changes a total.

**Void list.** If the NFC link drops after the customer signed, the phone re-sends the **same**
entry while the request is open; it never signs a different one. Otherwise the entry stays
`PENDING` (and still counts against `L`). The next entry's void list names every pending entry
since the last accepted one. A merchant who later claims a voided entry goes to manual review; the
customer is not charged until it is resolved.

**Limits.**

| Scope | Limit |
|---|---|
| Per batch | total ≤ `L`, at most `n` payments |
| Per customer | one open batch across all apps and phones (BVN/NIN); Tier B gets half |
| Per merchant | ₦50,000 per 12 h sync window by default (₦20,000–₦100,000); zero if not synced in 12 h |
| Scheme-wide | no new batches once open exposure reaches what the loss reserve covers |

**Devices.** Android 12+ only (API 31, needed for `setMaxUsageCount(1)`). Tier A keeps keys in
StrongBox (full limit); Tier B in the TEE (half limit). Attestation must chain to Google's root,
verified boot on, bootloader locked, app identity matching, and the usage limit and auth
requirement in the **hardware-enforced** list. Everything else, including iPhones for now, pays
online only.

---

## An offline payment: two taps

The customer phone emulates a card (Android HCE); the merchant phone is the reader (`IsoDep`).
Every message is split into chunks of at most 255 bytes, because short APDUs are all NFC allows.
Signatures are checked only on the reassembled whole, so a corrupted chunk can only cause a decline.

```mermaid
sequenceDiagram
    autonumber
    actor Cust as Customer
    participant CP as Customer phone<br/>(HCE card)
    participant MP as Merchant phone<br/>(reader)
    actor Merch as Merchant

    Merch->>MP: Enter amount

    rect rgba(100,150,255,0.12)
    Note over CP,MP: Tap 1: the request
    MP->>CP: SELECT AID F04F475401
    CP-->>MP: version + state 01 (ready)
    MP->>CP: PUT kind 01: merchant credential + signed request<br/>(merchant ID, POS ID, request ID, amount, nonce)
    CP->>CP: Check credential (OffGridTap-signed, not expired),<br/>request signed by POS key,<br/>amount ≤ L − running_total, unused key left
    CP-->>MP: 90 00
    end

    Note over CP: Field drops
    CP->>Cust: Show verified merchant name + amount
    Cust->>CP: PIN or strong biometric
    CP->>CP: Sign entry j with key j<br/>save as PENDING before sending (outbox)

    rect rgba(100,200,120,0.12)
    Note over CP,MP: Tap 2: the payment
    MP->>CP: SELECT
    CP-->>MP: state 02 + request_id (signed entry ready)
    loop until last chunk
        MP->>CP: GET kind 02
        CP-->>MP: chunk of payment bundle<br/>(cert, latest stamp, entries 1..j)
    end
    MP->>MP: Reassemble, run the 12 checks offline
    MP->>MP: Sign acceptance record<br/>(hash of entry j, merchant, POS, time)
    MP->>CP: PUT kind 03: acceptance record
    CP->>CP: Verify acceptance (POS key, entry hash, merchant)
    CP-->>MP: 90 00 → entry j ACCEPTED
    end

    MP->>Merch: Paid ✓
    Note over CP,MP: Later, whichever phone is online first uploads.<br/>The acceptance record is the claim.
```

Tap 1 and tap 2 are separate exchanges, so the customer can authenticate between them with the
phones apart. One long tap is only an optimisation.

---

## The 12 merchant checks

The merchant runs all of them offline. **Any failure is a decline, never a partial accept.**

| # | Check |
|---|---|
| 1 | Certificate has a valid OffGridTap signature and a supported version |
| 2 | Batch not expired; latest freshness stamp validly signed and ≤ 48 h old; merchant synced within 12 h |
| 3 | Customer, batch and device not on the block list |
| 4 | Entries 1..j present, no gaps, j ≤ n |
| 5 | Entry *i* signed by key *i* from the certificate |
| 6 | Every hash link matches; entry 1 links to the certificate |
| 7 | Nothing follows `CLOSE` |
| 8 | Amounts > 0 (0 only for `CLOSE`); running totals add up |
| 9 | New running total ≤ `L` |
| 10 | Void lists name only earlier pending entries and change no total |
| 11 | New entry names this merchant, POS, request ID, nonce and exactly the requested amount |
| 12 | Accepting won't exceed the merchant's offline acceptance limit |

The backend runs every check again at settlement. No layer trusts another layer's "already checked".
Verdicts (`ACCEPT`, `RESEND`, `DECLINE` + reason) are pinned by
[`test-vectors/merchant-verdicts.json`](test-vectors/merchant-verdicts.json).

---

## Settlement: from claim to merchant payout

Either phone can deliver a claim. The merchant's acceptance record is the proof; a customer-side
`PENDING` entry is never a claim. Payout always goes to the merchant's **registered** account,
never one named in an upload.

```mermaid
flowchart LR
    U1["Merchant upload<br/>POST /v1/claims"] --> V
    U2["Customer upload<br/>POST /v1/logs"] --> V
    V{"Verify full log<br/>+ acceptance record"}
    V -- "invalid" --> X["Refused<br/>(error code)"]
    V -- "valid" --> D{"(batch_id, entry_no)<br/>seen before?"}
    D -- "same body bytes" --> DUP["Duplicate:<br/>counted once"]
    D -- "different body" --> CF["Conflict: broken hardware<br/>pay both merchants from loss reserve,<br/>block the device"]
    D -- "new" --> Q[("settlement_jobs<br/>queue")]
    Q --> W["Settlement worker<br/>capture → payout<br/>retries with backoff"]
    W --> P["Partner adapter"]
```

Each claim moves through a state machine. The same transitions are enforced in Java
(`ClaimState`) and in Postgres (V2 migration). Capture and payout are separate steps, because a
bank can capture and then fail to pay out; a failed payout must never look like a paid merchant.

```mermaid
stateDiagram-v2
    [*] --> VALIDATED
    VALIDATED --> CAPTURE_PENDING
    VALIDATED --> REVIEW : voided, late, over limit, revoked POS
    REVIEW --> VALIDATED : approved
    REVIEW --> REJECTED : rejected
    CAPTURE_PENDING --> CAPTURED
    CAPTURE_PENDING --> CAPTURE_DEAD : max attempts (dead letter + alert)
    CAPTURE_DEAD --> CAPTURE_PENDING : retry
    CAPTURED --> PAYOUT_PENDING
    PAYOUT_PENDING --> PAID
    PAYOUT_PENDING --> PAYOUT_FAILED
    PAYOUT_FAILED --> PAYOUT_PENDING : retry
    PAID --> [*]
    REJECTED --> [*]
```

- **One claim per `(batch_id, entry_no)`.** Re-uploads are paid once. "Different" means different
  **body bytes**; envelopes with identical bodies are the same entry.
- **Claim window: 7 days** by backend receive time. After it, unclaimed entries are released and
  never charged; late genuine claims go to manual review.
- **Partner calls are idempotent** by OffGridTap's ID and have a status lookup, so after a timeout
  the worker asks what happened before trying again. Backoff doubles from 5 s up to 1 h, 12 attempts.
- Every movement is recorded in a double-entry **ledger** (customer hold, partner settlement,
  merchant payable, loss reserve) with invariants checked in code.

---

## Closing and releasing a batch

```mermaid
flowchart TB
    START(["Open batch"]) --> Q{"How does it end?"}

    Q -- "Customer goes online<br/>to pay or withdraw" --> CL["Phone signs CLOSE<br/>with the reserved key"]
    CL --> CL2["Platform verifies,<br/>finds final total T"]
    CL2 --> CL3["Partner releases L − T<br/>immediately"]
    CL3 --> RE{"Keep offline<br/>money ready?"}
    RE -- "yes" --> ARM["Re-arm:<br/>new keys + new hold"]
    RE -- "no" --> DONE(["Done"])

    Q -- "Phone lost / away" --> TR["Timed release requested<br/>(POST /v1/batches/release)"]
    TR --> TR2["Block batch"]
    TR2 --> TR3["Wait 48 h after last stamp<br/>+ 12 h merchant sync window (~60 h)"]
    TR3 --> TR4["Release hold minus<br/>claims received"]
    TR4 --> LATE["Late claims →<br/>paid from loss reserve"]

    Q -- "7-day hard expiry" --> EXP["Claim window runs 7 days more,<br/>then the rest is released"]
```

**Freshness.** While online, the phone gets a new freshness stamp every 4 h (for Model C the
platform first confirms the hold is still in place). Offline spending stops 48 h after the latest
stamp. Hard expiry is 7 days.

**Losses OffGridTap still carries** (paid from a loss reserve held at the partner): conflicting
entries, a late claim after timed release, a hold broken by court order or freeze. A partner outage
at capture is not a loss: it is retried.

---

## Trust: keys and who signs what

Trust rests only on the phone's secure hardware (single-use keys, per-use authentication) and
OffGridTap's server-side signing keys. **Assume every phone, host app and merchant is hostile.**

```mermaid
flowchart TB
    ROOT["🔐 OffGridTap root key<br/>one per environment, offline<br/>public key ships in the app (RootKey)"]
    KL["KeyList<br/>(version never goes down)"]
    ROOT -- "signs only" --> KL

    KL --> BK["Batch-certificate key"]
    KL --> SK["Freshness-stamp key"]
    KL --> MK["Merchant-credential key"]
    KL --> YK["SYNC key"]

    BK -- signs --> CERT["Batch certificate"]
    SK -- signs --> STAMP["Freshness stamp"]
    MK -- signs --> CRED["Merchant credential<br/>(≤ 30 days)"]
    YK -- signs --> MSYNC["Merchant sync answer<br/>(time, block list, limit, sync_seq)"]

    subgraph Phone["Phone secure hardware (StrongBox / TEE)"]
        PK["Single-use keys pk1…pkn<br/>usage limit 1, auth on every use"]
        DK["Device key<br/>(signs API requests)"]
        POS["POS key<br/>(merchant phone)"]
    end

    CERT -. "lists" .-> PK
    PK -- signs --> ENT["Log entries"]
    CRED -. "names" .-> POS
    POS -- signs --> ACC["Acceptance records<br/>+ payment requests"]
    DK -- signs --> DR["DeviceRequest<br/>(over a platform nonce)"]
```

- Separate OffGridTap keys per job; every signed object carries a key ID, and verifiers check key
  purpose and revocation.
- Phones take OffGridTap keys only from a root-signed `KeyList` and refuse a list older than the one
  they hold.
- **No phone wall clock is trusted.** "Now" = server time at last sync + monotonic elapsed time.
  After a reboot, sync before accepting offline.
- Sandbox: issuer and root keys are local, gitignored files under `platform/secrets/`. Production
  refuses to start until KMS/HSM and offline-root signing exist (`StartupGuard`).

---

## Encoding rules

All messages are **deterministic CBOR** (RFC 8949 §4.2.1), never JSON. Mandatory for every
implementation (backend, simulator, both SDKs):

1. **Sign and hash the bytes you received**, never re-encoded bytes. `prev_hash` is SHA-256 of the
   previous entry's stored bytes.
2. **Reject non-canonical input**: wrong key order, non-shortest integers, indefinite lengths.
3. **Tiny CBOR subset**: unsigned integers, byte strings, arrays, maps with integer keys. No floats
   (amounts are integer kobo), no text in signed data, no tags. Our own encoder and strict decoder.
4. **Signatures are raw 64-byte `r||s`, low-S.** Android Keystore's DER is converted at the
   boundary; every decoder rejects high-S.
5. **A CDDL schema per message** ([`docs/cddl/offgridtap.cddl`](docs/cddl/offgridtap.cddl)) and
   [test vectors](test-vectors/README.md), valid and deliberately broken, that every
   implementation must reproduce.

Message types: `BatchCertificate`, `FreshnessStamp`, `LogEntry`, `PaymentRequest`,
`PaymentBundle`, `AcceptanceRecord`, `MerchantCredential`, `MerchantSync`, `KeyList`,
`DeviceRequest`.

---

## Repository layout

```mermaid
flowchart BT
    PROTO["<b>protocol</b><br/>CBOR · messages · P-256<br/>verifiers (12 checks) · NFC codec<br/><i>Java 11, zero runtime deps</i>"]
    CORE["<b>phone-core</b><br/>CustomerWallet · MerchantTerminal<br/>CardService · ReaderSession<br/><i>Java 11, zero runtime deps</i>"]
    SIM["<b>simulator</b><br/>software keys · FakePlatform<br/>HttpPlatform · scenarios · CLI"]
    PLAT["<b>platform</b><br/>Spring Boot 4.1 · Java 21<br/>Postgres + Flyway"]
    MOCK["<b>mock-partner</b><br/>in-memory bank<br/>holds over HTTP"]
    PAY["<b>offgridtap-pay</b><br/>Flutter two-phone demo app<br/>(Kotlin engine)"]
    BENCH["<b>flutter-bench</b><br/>hardware test bench<br/>(StrongBox, HCE, chunking)"]

    CORE --> PROTO
    SIM --> CORE
    PLAT --> PROTO
    PAY -- "composite build" --> CORE
    BENCH -- "composite build" --> CORE
    PLAT -. "HTTP" .-> MOCK
    PLAT -. "tests only" .-> SIM
    PLAT -. "tests only" .-> MOCK

    classDef ship fill:#d9f2e3,stroke:#2f8f5b,color:#111
    class PROTO,CORE ship
```

Green modules **ship inside partner apps** (via the Android SDKs). They compile against the Java 11
API and may have no external runtime dependency; both rules are enforced by the build
(`checkNoRuntimeDependencies`, part of `check`).

| Path | What | Ships? |
|---|---|---|
| `protocol/` | Messages, CBOR, signatures, verifiers, NFC codec | Yes: backend + Android SDKs |
| `phone-core/` | `CustomerWallet`, `MerchantTerminal`, `CardService`, `ReaderSession`; Keystore, storage, HTTP and clock behind interfaces | Yes: wrapped by the Android SDKs |
| `simulator/` | Software keys, stores with crash injection, `FakePlatform`, `HttpPlatform`, `NfcLink`, scenarios, CLI | No: dev tool |
| `platform/` | The backend: issuing API, attestation, claims engine, ledger, settlement worker, merchant sync, hold adapter | Backend only |
| `mock-partner/` | A stand-in bank: holds, captures, payouts, releases over HTTP; fault injection under `/dev/**` | No: dev tool |
| `offgridtap-pay/` | Flutter demo app: one phone pays, the other receives, on the real `phone-core` | No: demo |
| `flutter-bench/` | Flutter app proving single-use keys, HCE and chunking on real phones; iOS App Attest spike | No: test bench |
| `test-vectors/` | The protocol contract: exact bytes, hashes, signatures, verdicts | Contract |
| `docs/` | Protocol, API, threat model, iOS profile, deployment checklist, CDDL | — |
| `tasks/todo.md` | Work tracking | — |

Platform packages:

| Package | Responsibility |
|---|---|
| `api` | CBOR request handling, `DeviceRequest` verification, nonces, admin token and request-size filters |
| `attest` | Android key attestation (Google `keyattestation` 0.4) + OffGridTap policy; simulator verifier for sandbox |
| `integrity` | Play Integrity check (sandbox stub until Google Cloud access) |
| `keys` | Issuer keys and root-signed key list (local files in sandbox) |
| `issuing` | Enrolment and batch issuance, freshness stamps |
| `partner` | `HoldAdapter` (place / check / capture / pay / release) and its HTTP implementation |
| `claims` | Claims engine, claim state machine, manual review cases |
| `settlement` | Settlement worker (capture → payout queue), timed releases, reconciliation, alerts |
| `ledger` | Double-entry ledger and its invariants |
| `merchants` | Signed merchant sync, block list, per-merchant limits, sandbox admin routes |

---

## Getting started

**Prerequisites:** JDK 21, Gradle (use the installed `gradle`; the wrapper's first download can
time out on slow networks), and Docker via [Colima](https://github.com/abiosoft/colima) for the
platform's Testcontainers tests.

```bash
colima start                                   # Postgres for platform tests (Testcontainers)
gradle check                                   # all tests + Java 11 API + no-runtime-dependency rules
```

**See a payment end to end, no backend needed:**

```bash
gradle :simulator:run --args=demo              # narrated Model C payment, in-memory fake platform
gradle :simulator:run --args=scenarios         # every end-to-end and fault scenario
```

**Against the real platform and mock bank:**

```bash
# Two random secrets, 16+ characters each, kept out of git
export A=$(openssl rand -hex 24) P=$(openssl rand -hex 24)

# Terminal 1: the mock bank on 8081
gradle :mock-partner:bootRun --args="--server.port=8081 --mockpartner.token=$P"

# Terminal 2: the platform on 8080 (needs an `offgridtap` database on local Postgres)
gradle :platform:bootRun --args="--offgridtap.admin-token=$A --offgridtap.partner-token=$P"

# Terminal 3: the same story, live
export OFFGRIDTAP_ADMINTOKEN=$A MOCKPARTNER_TOKEN=$P
gradle :simulator:run --args="demo --live"     # options: --platform URL --bank URL
```

The shared secrets fail closed: without `admin-token` the `/v1/admin/**` routes are off; without
`mockpartner.token` the mock bank refuses everything. Issuer keys are created on first run under
`platform/secrets/` (gitignored). Sandbox defaults live in
[`platform/src/main/resources/application.yml`](platform/src/main/resources/application.yml).

**Regenerate test vectors** only when the protocol changes on purpose, and tell the SDK team:

```bash
gradle :protocol:generateVectors
```

---

## Running the sandbox with Docker

```mermaid
flowchart LR
    PH["📱 Phones<br/>(demo app)"]
    subgraph compose["docker compose"]
        PLAT["platform<br/>:8080"]
        BANK["mock-bank<br/>:8081"]
        DB[("db<br/>Postgres 16<br/>profile: local-db<br/>not published")]
        VOL[["platform-secrets<br/>volume<br/>issuer + root keys"]]
        PG[["pgdata<br/>volume"]]
    end
    PH -- "HTTPS / CBOR" --> PLAT
    PH -. "demo setup" .-> BANK
    PLAT -- "partner token" --> BANK
    PLAT --> DB
    PLAT --- VOL
    DB --- PG
```

```bash
cp .env.example .env          # replace every value; generate tokens with: openssl rand -hex 24
docker compose up -d --build
```

- One `Dockerfile` builds both services (`--build-arg MODULE=platform|mock-partner`): Gradle build,
  Spring Boot layer extraction, then a JRE-only, non-root runtime image.
- Run **one replica** of each service: the platform keeps its issuer keys on a volume and the mock
  bank keeps accounts in memory.
- For a managed Postgres, drop `COMPOSE_PROFILES=local-db` and set `DB_HOST` (and
  `DB_URL_PARAMS=?sslmode=require` for TLS).
- To pull CI-built images instead of building, set `PLATFORM_IMAGE` and `MOCK_BANK_IMAGE`
  (published to GHCR from `main`).
- Health checks are unauthenticated and detail-free: point the host's restart check at
  `/actuator/health/liveness` (does not depend on Postgres); `/actuator/health/readiness` includes
  the database.

---

## Platform API

Phones talk to the platform over HTTPS with deterministic CBOR bodies (`application/cbor`), so the
SDK needs no JSON library. Phone calls are `DeviceRequest` envelopes signed by the phone's attested
device key over a one-time nonce. Errors are an HTTP status plus `X-OffGridTap-Error: <CODE>`;
codes are stable and contain no personal data.

| Call | Purpose |
|---|---|
| `POST /v1/challenge` | One-time nonce + server time |
| `GET /v1/keys` | Root-signed key list |
| `POST /v1/devices` | Enrol a device (attestation chain, integrity token) |
| `POST /v1/batches` | Request a batch (places the hold, returns certificate + stamp) |
| `POST /v1/batches/stamp` | Refresh the freshness stamp |
| `POST /v1/logs` | Customer uploads its log |
| `POST /v1/claims` | Merchant uploads acceptance records |
| `POST /v1/batches/release` | Request a timed release |
| `POST /v1/merchants/sync` | Signed merchant sync (block list, limits, credential) |
| `POST /v1/admin/**` | Sandbox only: merchants, limits, revocations, blocks, review decisions |

Full payloads: [`docs/api.md`](docs/api.md).

---

## CI/CD

| Workflow | Triggers | Does |
|---|---|---|
| [`backend.yml`](.github/workflows/backend.yml) | Push / PR touching backend modules, vectors, build or Docker files | `gradle check` (incl. Testcontainers Postgres); builds both images; pushes to GHCR from `main` and `v*` tags; sandbox deploy from `main` |
| [`apps.yml`](.github/workflows/apps.yml) | Push / PR touching the Flutter apps, `protocol` or `phone-core` | `flutter analyze`, release APK build for both apps (arm64 uploaded); `v*` tags attach APKs to a GitHub Release |

Dependabot keeps GitHub Actions and Docker base images current.

---

## Security rules

Full list and the test proving each control: [`docs/threat-model.md`](docs/threat-model.md).

- **Nothing an SDK computes is trusted unless a hardware key signed it.** The merchant re-checks the
  whole log; the backend re-checks everything again.
- **Authentication** is the device lock-screen PIN or a strong biometric, hardware-enforced, on
  every key use. No custom in-app PIN as the security layer.
- **SDKs are in-process libraries**, not hosted services. Phones can't be hotfixed, so control lives
  server-side: minimum SDK version, block list, remote limits. Refusing stamps disables an SDK
  version offline within 48 h.
- **Never commit a secret**: private keys (test keys included), credentials, tokens, `.env` files,
  keystores. Committed files hold public keys only.
- **Never log** keys, full entries, BVN/NIN, amounts or merchant names: SDK logs end up in partners'
  crash reporters. Error codes only (Nigeria Data Protection Act 2023).
- **Near-zero dependencies.** `protocol` has none at runtime; SDKs bundle nothing a host app might
  also ship.
- **Sandbox and production use separate keys** and trusted-key lists.

---

## Documentation

| Document | Covers |
|---|---|
| [`docs/protocol.md`](docs/protocol.md) | Bytes, hashes, signatures, trusted time, the two-tap exchange, merchant and backend checks, NFC transport |
| [`docs/api.md`](docs/api.md) | Platform API v1: calls, payloads, error codes |
| [`docs/threat-model.md`](docs/threat-model.md) | Threats and controls: phones, protocol abuse, network, signing keys, data, supply chain |
| [`docs/cddl/offgridtap.cddl`](docs/cddl/offgridtap.cddl) | Schema for every message |
| [`test-vectors/README.md`](test-vectors/README.md) | The contract every implementation must pass |
| [`docs/ios-profile.md`](docs/ios-profile.md) | Draft: App Attest counter as the iPhone single-use key |
| [`docs/deployment-checklist.md`](docs/deployment-checklist.md) | What must be true before production |
| [`CLAUDE.md`](CLAUDE.md) | Design decisions, build phases, open questions |

---

## Security

Found a vulnerability? Please report it privately, not in a public issue. See
[`SECURITY.md`](SECURITY.md).

## License

Proprietary. Copyright (c) 2026 David Adisa. All rights reserved. The source is visible for review
only; using, copying, modifying or distributing it needs written permission. See
[`LICENSE`](LICENSE).
