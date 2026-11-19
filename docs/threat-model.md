# OffGridTap threat model (DRAFT)

**Principle:** design as if every phone, every host app and every merchant might be hostile.
Security rests on only two things we control:

1. **The phone's secure hardware:** single-use keys, and per-use device PIN/biometric enforced
   by the hardware.
2. **Our server-side signing keys**, kept in an HSM or cloud KMS.

Everything else is defence in depth. Nothing an SDK computes is trusted by the merchant or the
backend unless a hardware key signed it. The merchant re-checks the whole log; the backend
re-checks everything again. **Never add a "the SDK already checked this" shortcut.**

Each row: the threat, the control that stops it, the test that proves it, and when it's built.
Phases: P0 protocol, P1 simulator, P2 issuing, P3 settlement, P4 merchant sync, SDK = mobile
work, Ops = release/process.

## 1. Compromised phone or host app

| Threat | Control | Test | When |
|---|---|---|---|
| Rooted phone, Frida hooks change SDK logic at runtime | Merchant and backend verify every signature, hash link and total themselves; nothing unsigned is trusted | Simulator sends logs with forged totals, skipped entries, wrong keys: every one declined (merchant) and rejected (backend) | P0, P1, P3 |
| Host app (same process) calls SDK internals to sign silently | Every key requires device PIN or strong biometric, hardware-enforced (`setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG \| AUTH_DEVICE_CREDENTIAL)`) | Device test: signing without auth fails; attestation shows auth requirement in hardware-enforced list | SDK, P2 |
| Backend issues a batch to a key without per-use auth | Attestation verifier rejects keys whose auth requirement or usage limit 1 is not hardware-enforced | `AttestationPolicyTest` (each property removed) and `GoogleAttestationVerifierTest` (real verifier on generated chains: software-list-only usage limit, no per-use auth, untrusted root, revoked intermediate, swapped key, stale challenge) | P2 ✓ |
| Deferred checks (simulator attestation, integrity stub) issue real batches | Both are sandbox-only; the platform refuses to start with either while production issuer keys are loaded; every enrolment stores its verdict sources so stub-era devices can be made to re-verify | `StartupGuardTest`; `enrolmentRecordsWhereEachVerdictCameFrom` | P2 ✓ |
| Batch certified without money behind it | Certify only after the partner confirms the hold; refused hold or partner outage → no certificate; certificate failure → hold released; hold must outlast batch expiry + claim window + margin | `noBalanceMeansNoHoldAndNoBatch`, `partnerOutageIssuesNothingAndTheRetryWorks` | P2 ✓ |
| Network retry places two holds or issues two batches | Request ID idempotency; one open batch per customer enforced by a unique index | `retryWithSameRequestIdReturnsTheSameBatchAndOneHold`, `secondBatchWhileOneIsOpenIsRefusedWithoutAnotherHold` | P2 ✓ |
| Forged or replayed API requests | Every request signed by the attested device key, carrying a one-time 5-minute nonce and the endpoint code; enrolment proves possession of the key being enrolled | `replayedNonceIsRefused`, `requestFromAnotherKeyOrUnknownDeviceIsRefused`, `requestSentToTheWrongEndpointIsRefused` | P2 ✓ |
| Broken hardware double-spend hidden at an unclaimed position | Every entry from every upload stored by (batch, position, body hash) and compared at every position; first lineage = history 1 (hold), any other lineage = reserve; batch and device blocked | `conflictAtAnEarlierUnclaimedPositionIsDetected` | P3 ✓ |
| Same claim paid twice (both phones, or a race) | One claim per (batch, entry, history), insert-or-nothing under a primary key | `bothPhonesUploadingTheSameClaimMakeOneClaim`, `simultaneousUploadsOfTheSameClaimMakeExactlyOne` | P3 ✓ |
| Forged claim: invented acceptance, spliced certificate, someone else's log | Certificate must equal the issued bytes; full log re-verified (`LogChecks`, shared with the merchant); acceptance must be signed by a registered, unrevoked POS key over that exact entry; customer uploads only for their own batch | `acceptanceFromAnUnregisteredKeyIsRefused`, `bundleWithAnotherCertificateIsRefused`, `customerCannotUploadSomeoneElsesBatch`, `pendingEntryWithoutAcceptanceIsNotAClaim` | P3 ✓ |
| Bank outage turns into a loss (capture never happens before the hold lapses) | Postgres job queue with backoff and dead letter; capture idempotent by our ID; HOLD_EXPIRY_RISK alert for captures still pending near hold expiry | `bankDownDuringCaptureDelaysButDoesNotLose`, `captureGoesToDeadLetterWhenRetriesRunOut`, `pendingCaptureNearHoldExpiryRaisesAnAlert` | P3 ✓ |
| Lost bank answer causes a double capture or double payout | Before any retry, ask the bank for the status by our idempotency ID | `lostCaptureAnswerIsNotCapturedTwice`, `payoutOutageThenRecoveryPaysOnce` | P3 ✓ |
| Failed payout looks like a paid merchant | Capture and payout separate; `PAYOUT_FAILED` is its own state; money stays in merchant payable; alert | `failedPayoutIsVisibleAndNotPaid` | P3 ✓ |
| Ledger shows money the bank never moved | Post only on bank confirmation; pending work lives in jobs | `bankDownDuringCaptureDelaysButDoesNotLose` (nothing posted while unconfirmed) | P3 ✓ |
| CLOSE releases money still owed to merchants | Release only L − T; remaining hold = T − captured; only an OPEN batch on the first history closes; release idempotent at the bank and asked-before-retry | `remainingHoldIsTMinusCaptured`, `closeReleasesUnusedRoomAndTStaysHeldUntilCaptured`, `closeUploadedTwiceReleasesOnce`, `lostReleaseAnswerReleasesOnce`, `closeOnABlockedBatchReleasesNothing` | P3 ✓ |
| Merchant with a real acceptance for an entry the customer voided is either refused (merchant loses) or paid blindly (customer charged for a payment they believe failed) | Claim recorded in `REVIEW` with a case; only an approval moves money; rejection final; void seen after payment → alert | `claimOnAVoidedEntryGoesToReviewAndApprovalPaysFromTheHold`, `rejectedReviewNeverPaysAndCannotBeReopened`, `voidSeenAfterTheClaimRaisesAnAlert` | P3 ✓ |
| Unclaimed money held forever, or a late claim charges a customer whose hold was released | Window ends 7 days after CLOSE/expiry (platform time); unclaimed released, never charged; money for claims in flight kept (+ alert); late claim → review, paid from the reserve | `windowReleasesUnclaimedMoneyAndALateClaimIsReviewedAndPaidFromTheReserve`, `windowKeepsMoneyForClaimsInFlight` | P3 ✓ |
| Lost phone keeps the customer's money held forever, or a timed release frees money a merchant is still owed | Partner-vouched request blocks the batch at once (no further stamps); release 60 h after the last stamp; held minus claims in flight; later first-history claims paid from the reserve + customer receivable; conflict-blocked batches on the same timer, never a receivable | `lateClaimAfterTimedReleaseIsPaidFromTheReserveAndRecordedAsOwed`, `requestBlocksAtOnceStopsStampsAndIsIdempotent`, `unknownPartnerTokenIsRefused`, `conflictBlockedBatchIsReleasedOnTheTimerWithoutAReceivable` | P3 ✓ |
| Stamp issued while the batch is being blocked pushes offline use past the release time | Stamp time recorded only while the batch is OPEN (same row update), before signing; release time computed from the recorded last stamp | `requestBlocksAtOnceStopsStampsAndIsIdempotent` | P3 ✓ |
| Claim lands while the window/timed-release job counts what is owed, so the job releases money the claim needs | Uploads and both jobs take the batch row lock (`FOR NO KEY UPDATE`) | Covered by design; not race-tested | P3 |
| Hold placed but its batch never issued (issuing failed, release lost): customer money frozen | Reconciliation lists the partner's holds; an active hold no batch uses, older than the grace period, is released by a fixed ID | `holdWithNoBatchIsReleasedAfterTheGracePeriod` | P3 ✓ |
| Bank changes a hold without our instruction (freeze, court order, error), or a confirmation is lost | Hourly comparison of bank hold (amount, captured, released) with the ledger; mismatch alerts, never auto-corrects; dead releases from outages retried by ID | `holdChangedAtTheBankWithoutUsIsReported`, `releaseThatDiedOfAnOutageIsRetried` | P3 ✓ |
| Ledger tampered with or drifting | Journal append-only and balanced, enforced by Postgres triggers; claim state machine enforced in Postgres; invariants (balance, captured ≤ L, hold ≥ 0) checked after every test | `LedgerAndClaimsTest`, `@AfterEach` invariant checks | P3 ✓ |
| Stale backing: hold lapsed or reduced but the phone keeps refreshing | Stamp only if the partner reports the hold active, nothing released, expiry past batch + claim window | `stampRefreshWorksWhileTheHoldIsIntactAndStopsWhenItIsNot` | P2 ✓ |
| "What you see is not what you sign": screen shows ₦400, entry signs ₦4,000 | Merchant check 11: entry must name exactly the requested amount, merchant, POS, request ID, nonce. On screen: `filterTouchesWhenObscured` on confirm button; `FLAG_SECURE` on payment screens | Protocol test: entry with amount ≠ request declined. UI test: overlay cannot trigger confirm | P0, SDK |
| Modified or repackaged app, tampered phone | Key attestation (app identity, verified boot, locked bootloader) plus Play Integrity API at enrolment and every online refresh. Both online-only gates before a batch | Enrolment rejected for wrong package/signing cert, unlocked bootloader, failed integrity verdict | P2 |

## 1b. Protocol abuse

| Threat | Control | Test | When |
|---|---|---|---|
| Signature malleability: merchant makes `(r, n−s)` copy of an entry, signs a second acceptance over its hash, claims twice; backend sees "conflict", pays twice from reserve and blocks an innocent phone | Low-S required (signers normalize, decoders reject high-S). Conflict defined by **body bytes**, not envelope bytes | High-S envelope rejected; two envelopes with identical body deduplicated, not flagged as conflict | P0, P3 |
| Garbage acceptance marks entry ACCEPTED, so it escapes the next void list | Customer verifies acceptance: POS key from tap-1 credential, `entry_hash` = own entry j, IDs match | Acceptance with wrong key, wrong hash or wrong IDs leaves entry PENDING | P0, SDK |
| Dropped acceptance becomes a torn payment | Merchant re-send rule: identical entry for an accepted request returns the stored acceptance, not counted twice | Re-send after accept returns same acceptance; limit counted once | P0, P1 |
| One request accepts two entries | Request accepts at most one entry; entries for non-open requests declined | Second entry for same request declined | P0 |
| Merchant sets phone date back to accept expired batches/stamps | Trusted time: last-sync server time + `elapsedRealtime`; no trusted time after reboot until sync | Changing wall clock doesn't change verdict; after reboot, offline accept refused | P0, SDK |
| PAY uses the reserved CLOSE key, so the phone can't close | Merchant check 4: PAY `entry_no` < n | PAY at entry n declined | P0 |
| Revoked merchant still trusted by customer phones (no block list there) | Merchant credentials expire within 30 days; checked in tap 1 | Expired credential refused in tap 1 | P0, P2 |
| Modified SDK voids accepted entries to push honest merchants into review | Backend pays automatically when the customer's own upload holds a valid acceptance for an entry it voided, and flags the customer; alert on high void rates | `customerVoidingAnEntryItHoldsTheAcceptanceForIsPaidAndFlagged`, `manyVoidsFromOneCustomerRaiseAnAlert` | P3 ✓ |
| Sandbox-signed objects accepted in production | Separate keys and trusted-key lists per environment | Sandbox certificate fails production verification | P0, P2 |
| Hostile reader or card sends malformed APDUs, splices chunks, or floods data | Strict short-APDU parsing answered with status words; chunks only in order; identical resend is a no-op; different bytes at a used index abort; 16 KiB cap; integrity from whole-message decode and signatures | `NfcTransportTest` | P0, SDK |

## 2. Network and API

| Threat | Control | Test | When |
|---|---|---|---|
| Man-in-the-middle on phone ↔ backend | TLS everywhere; public-key pinning with backup pins shipped in every release | Pin rotation drill using a backup pin, without an app update | SDK, Ops |
| Requests forged from another device after enrolment | Each phone gets an attested **device key** (not a single-use key) and signs its API requests | Backend rejects requests unsigned, or signed by an unknown or blocked device key | P2 |
| Replayed API requests | Server-issued nonces or timestamps inside signed requests; reject reuse | Replay of a captured request rejected | P2 |

## 3. OffGridTap signing keys (crown jewels)

| Threat | Control | Test | When |
|---|---|---|---|
| One key leak compromises everything | **Separate keys per job:** batch certificates, freshness stamps, merchant credentials. Verifiers check the key's purpose, not just its signature | Certificate signed with the stamp key is rejected; and each other pairing | P0, P2 |
| Leaked batch key lets attackers mint batches | Keys in HSM/KMS, never exported. Key ID in every signed object. Merchant phones get the root-signed key list at each sync, so revocation reaches every merchant within the 12 h sync window | `revokedStampKeyIsDeclinedAfterTheNextSync` (simulator); backend rejects at once | P0, P2, P4 ✓ |
| Whoever answers a phone's first call chooses the keys it trusts | One root public key per environment ships in the app/SDK; every other key comes in a key list signed by it; the root signs nothing else and stays offline | `phonesWithAnotherRootTrustNothingFromThisPlatform`, vectors `key_list_not_signed_by_root`, `key_list_other_root`, `merchant_sync_forged_key_list` | P4 ✓ |
| Replay of an old key list re-trusts a revoked key | `list_version` only grows; phones refuse a list older than the one they hold (the customer keeps the version across batches) | `keyListRollbackIsRejected` | P4 ✓ |
| Man-in-the-middle stales or empties the merchant's block list, time or limit | Sync answer signed by a `SYNC` key from the root-signed list; must echo the POS's nonce and carry a higher sequence; otherwise nothing changes and the POS goes stale after 12 h | `alteredSyncAnswerIsRejectedAndChangesNothing`, `replayedSyncAnswerIsRejected`, `lowerSyncSequenceIsRejected`, `terminalGoesStaleTwelveHoursAfterItsLastGoodSync`, vector `merchant_sync_wrong_purpose` | P4 ✓ |
| KMS throttles stamp signing | Capacity plan: every active customer needs a stamp every 4 h. Check KMS rate limits and cost at target scale | Load test with the simulator at target customer count | P2 |

## 3a. Merchant sync and limits (P4)

| Threat | Control | Test | When |
|---|---|---|---|
| Replayed sync request creates a fake sync record (corrupting window checks) | POS-signed request over a one-use platform nonce | `replayedSyncAnswerIsRejected` (phone side); nonce consumed per request | P4 ✓ |
| Blocked batch or customer keeps being accepted offline | Block list in every sync; blocked batches get no new stamps, so entries can drop 49 h after the last stamp; blocked customers get no batches and their open batches are blocked | `blockedBatchReachesMerchantsAtTheirNextSyncAndExpiresFromTheList`, `blockedCustomerIsDeclinedAndGetsNoNewBatch` | P4 ✓ |
| Modified merchant app ignores its offline limit | Acceptances carry `sync_seq`; platform sums per window against the limit stored with that sync; unknown sequence refused; stamp newer than the next sync flags a mislabelled window; merchant flagged; reserve-funded over-limit claims to review, hold-funded paid | `overLimitHoldClaimIsPaidAndTheMerchantFlagged`, `overLimitReserveClaimGoesToReview`, `acceptanceNamingAnUnknownSyncIsRefused`, `acceptanceLabelledWithAnOlderWindowThanItsStampIsFlagged`, `loweredLimitDoesNotFlagAnEarlierWindow` | P4 ✓ |
| Reserve exposed beyond what it can pay | Total active merchant limits may not exceed the reserve hold's outstanding amount (limit changes, un-revocation and new POS refused) | `limitsCannotExceedWhatTheReserveCovers` | P4 ✓ |
| Payout redirected from a phone | Payout account set only by the admin call; sync takes no account field; re-provisioning keeps the account | `payoutAccountCannotBeChangedFromAPhone` | P4 ✓ |
| Revoked merchant keeps getting paid | Refused at sync (honest app stops within 12 h); credentials last 72 h (customer phones stop within 72 h); its claims go to review; re-provisioning never lifts a revocation | `revokedMerchantCannotSyncAndItsClaimsGoToReview`, `credentialIsRenewedAtSync` | P4 ✓ |
| Customer phone keeps a revoked issuer key until its next refill (up to 7 days) | Customers get the key list with each batch only; stamps don't carry it | Open: consider sending the key list with stamp refreshes | Later |

## 4. Data and privacy (Nigeria Data Protection Act 2023)

| Threat | Control | Test | When |
|---|---|---|---|
| Log on phone read by other apps or from backups | Encrypt at rest with a Keystore-backed AES key | Device test: data unreadable after extracting app storage | SDK |
| Personal data leaks via logs and crash reports (host apps ship logs to third-party crash tools) | Never log keys, full entries, BVN/NIN, amounts, merchant names. Log error codes only | Lint/test that fails on logging calls with sensitive types; review SDK log output | SDK, all |
| Backend over-collects | Minimal, pseudonymous data (`customer_ref`, not BVN, in protocol messages) | Schema review | P0, P2 |

## 5. Supply chain

| Threat | Control | Test | When |
|---|---|---|---|
| Vulnerable or hijacked dependency | Near-zero dependencies: hand-written CBOR subset; Android's own HTTP and crypto. `protocol` module has **no runtime dependencies** | Build fails if `protocol` gains a runtime dependency | P0, SDK |
| Hijacked release ships into bank apps | Signed artifacts, SBOM per release, locked-down CI, protected publishing account (hardware 2FA) | Release checklist; signature verification in a sample-app build | Ops |

## 6. Reliability on real phones

| Threat | Control | Test | When |
|---|---|---|---|
| Doze and aggressive OEM battery management (Tecno, Infinix, itel, Xiaomi) kill the 4 h refresh | Refresh on app open, on network regained, and opportunistically via WorkManager. Never depend on the schedule | Pilot metric: share of customers whose stamp went stale | SDK, pilot |
| Buggy Keystore/StrongBox on some brands (silent failures, slow signing, early storage exhaustion) | Device test lab built on phones Nigerians actually carry; block failing models remotely via attestation data | Per-model device test suite (Final Solution Design p. 43) | SDK, P2 |
| NFC reader times out | Card-emulation handler replies fast; signing and DB writes off the main thread; signing happens between the two taps | Timing measured on real phone pairs | SDK |
| Two threads sign entry j | Single lock around "build entry → sign → save PENDING" (`CustomerWallet` is fully synchronized) | Scenario `concurrent_approve` (done); repeat on Android | P1 ✓, SDK |
| Crash loses a signed entry | Save PENDING durably before sending. A crash between the hardware signing and the save spends the key with no stored entry: the next attempt finds the key used, the batch goes BROKEN (timed release). Nothing was sent, so no money moves | Scenarios `customer_crash_while_saving_signed_entry`, `customer_crash_while_saving_acceptance`, `merchant_crash_while_saving_acceptance`, `FileStoreTest` (done); repeat on Android | P1 ✓, SDK |
| Rollback: restore an old app backup to re-spend | Single-use keys: the restored app's key j is already spent | Scenario `rollback_blocked_by_single_use_keys`; with keys that could sign twice, `broken_hardware_conflict_detected` shows the platform catches it | P1 ✓, device tests |
| Torn tap: field drops or an answer is lost mid-exchange | Re-send the same entry; merchant returns the stored acceptance; nothing counted twice | Scenarios `nfc_drop_tap1_every_exchange`, `nfc_drop_tap2_every_exchange`, `lost_acceptance_resend` | P1 ✓ |
| Storage migration loses a PENDING entry | Every migration tested against real data from every previous SDK version | Migration test suite with fixtures per version | SDK |

## 7. Running an SDK in production

| Concern | Control | When |
|---|---|---|
| Bad release on phones we can't patch | Semantic versioning; tiny public API; backend enforces minimum SDK version; stop stamps to a bad version (offline use dies within 48 h) | P2, Ops |
| Host app's R8 breaks the SDK | Ship consumer R8 rules with the AAR | SDK |
| Dependency version conflicts (e.g. OkHttp) | Bundle no library the host might also use | SDK |
| Blind to failures across partner apps | Own telemetry: error codes, timings, SDK version, phone model — no personal data | SDK, P2 |
| Partners guessing at failures | Stable error codes and callbacks, not raw exceptions | SDK |
| Partner go-live blockers | Third-party pentest and security review, sandbox, sample app, integration docs, incident response process — start early, they take weeks | Ops |
