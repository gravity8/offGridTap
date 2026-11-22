# Security fixes — from pentest review (started 2026-11-21)

Method: failing test first, then fix. Surgical. `gradle check` green before moving on.
Scope: security findings only. Branch off `main` before committing.

## Backlog (impact-ordered, but doing clean/self-contained first)

- [x] **#4 Body-size cap (Medium, proved live).** Added `RequestSizeLimitFilter` (8 MiB cap on
  `/v1/**`, enforced on Content-Length and while reading). `ApiException.payloadTooLarge`. 5 unit
  tests green.
- [x] **#5 Revocation list max-age (Medium).** `CachedRevocationList` now takes an injected fetch,
  fails closed past a 24 h max age, and backs off retries (1/min) instead of hammering under the
  lock on every attestation. 5 unit tests green.
- [x] **#3 Device OS/patch policy (Medium).** `KeyFacts` now carries `osVersion` + `osPatchLevel`,
  read from the hardware-enforced list. `AttestationPolicy` (now clock-aware) rejects below Android
  12 (API 31) and patches older than 12 months, for both key kinds. `TestChains` plumbs both.
  27 attestation tests green (incl. new old-OS / stale-patch cases, pure + real-chain).
- [x] **Merchant request-map pruning (Low-Med).** `MerchantTerminal.prune` drops requests older
  than 48 h (the offline window) and caps the map at 512, oldest-first; called on `newRequest` and
  `sync`. Field tightened to `LinkedHashMap`. 5 unit tests green.
- [x] **#1 Reserve pay-out after timed release (High — revised). Rule A.** A first-history reserve
  claim after a *customer* timed release goes to REVIEW only when its acceptance was made under a
  sync the merchant pulled after `release_requested_at` (provable: `merchant_syncs.synced_at` vs
  `batches.release_requested_at`). Honest-late claims still auto-pay. `Reviews.resolve` REJECT now
  deletes the receivable so a rejected claim charges nothing. New reason `AFTER_TIMED_RELEASE` +
  V9 migration. 2 new tests + 37 existing claims/settlement/ledger tests green.
  *Residual (documented): a merchant who freezes its sync and uses a stale stamp isn't caught by A;
  bounded by hardware-signed entries + cap L + it being the customer's own authorized spend.*
- [x] **#2 Partner-token replay → device takeover (High — partial in-code).** `EnrolmentService`
  caps devices per customer at 5 (`DEVICE_LIMIT`, 403) to bound a stolen token's blast radius.
  1 integration test green. **Still the partner contract (flagged, NOT done in code):** single-use /
  short-lived / purpose-scoped tokens, and new-device notification — can't be done without partner
  cooperation; the device cap is only a partial mitigation.

## Sandbox deploy (SimpliCloud) — shared-secret stopgap for #6 (2026-11-22)
Fail closed: an unset token disables the routes, never opens them. Constant-time compare; tokens
must be ≥ 16 chars or the app refuses to start.
- [x] Platform `/v1/admin/**` requires `X-OffGridTap-Admin-Token` = `offgridtap.admin-token`
  (`AdminTokenFilter`). 7 unit tests.
- [x] Mock bank: every route requires `X-OffGridTap-Partner-Token` = `mockpartner.token`
  (`PartnerTokenFilter`). 5 unit tests. Platform sends it (`offgridtap.partner-token`).
- [x] Clients send the tokens: `HttpPlatform` (admin routes only; env `OFFGRIDTAP_ADMINTOKEN`),
  `MockBankClient` (env `MOCKPARTNER_TOKEN`), `HttpHoldAdapter`. `PlatformTestSupport` sets per-run tokens.
- [x] `gradle check` green; run settings documented in CLAUDE.md.

## Demo app — real two-phone payment (after the stopgap)
Send = card (payer, CustomerWallet + CardService), Receive = reader (merchant, MerchantTerminal +
ReaderSession). Real sandbox backend. Each phone is set up as both customer and merchant.
- [x] `phone-core`: read-only `CustomerWallet.pendingRequest()` (2 tests, simulator).
- [x] Mock bank: a payout to one of its own accounts credits it (2 tests), so the receiver's balance
  rises after settlement.
- [x] Native Kotlin (`offgridtap-pay/android/.../pay/`): `Keys.kt` (single-use keys armed by the
  fingerprint, device + POS keys), `Storage.kt` (file store, restart-safe clock), `Net.kt` (platform +
  mock bank clients), `Engine.kt` (both roles, history, sync), `PayHceService.kt`, `MainActivity.kt`.
- [x] Flutter UI: setup, balance card, transaction history, Send/Receive sheets, notifications, terminal.
- [x] APK builds (`~/Downloads/offgridtap-pay.apk`). **Not yet tested on the phones.**

## Deploy (containers)
- [x] Multi-stage `Dockerfile` (Gradle build → Spring Boot layer extract → JRE, non-root), one file
  for both services via `MODULE`. `.dockerignore` keeps secrets out.
- [x] `docker-compose.yml` (Postgres internal, platform 8080, mock bank 8081, keys on a volume) +
  `.env.example`. Verified locally: env binding, tokens, key persistence, and the full live demo.
- [ ] Deploy to SimpliCloud.

## Deferred (need external pieces, on deployment-checklist)
- #6 admin auth → authenticated back office (checklist step 9). Stopgap in progress above.
- Low: adapter http→https+mTLS (step 6/12); old test keys purge from git history; one-open-batch
  per BVN/NIN (needs 2nd partner); void-vs-honest-merchant review default.

## Notes
- Pentest ran against a throwaway Postgres container + 256 MB platform; torn down. Repo untouched.
