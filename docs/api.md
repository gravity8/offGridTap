# OffGridTap platform API, v1 (issuing + claims)

Phones talk to the platform over HTTPS. Bodies are deterministic CBOR (`application/cbor`) in
the same subset as the protocol, so the SDK needs no JSON library. Phone-to-platform calls are
`DeviceRequest` envelopes ([CDDL](cddl/offgridtap.cddl), message type 7): signed by the phone's
attested **device key**, carrying a one-time **nonce** from `POST /v1/challenge` and the
endpoint code.

Errors: HTTP status plus a header `X-OffGridTap-Error: <CODE>`. Codes are stable and contain no
personal data.

## Calls

| Call | Request | Response map |
|---|---|---|
| `POST /v1/challenge` | empty | `0` nonce (16 B), `1` server time |
| `GET /v1/keys` | — | `0` server time, `1` key list envelope (signed by the root) |
| `GET /v1/keys/root` | sandbox only, dev tools | `0` root key ID, `1` root public key |
| `POST /v1/devices` | DeviceRequest, endpoint `1` (enrol) | `0` device_id, `1` customer_ref |
| `POST /v1/batches` | DeviceRequest, endpoint `2` | `0` certificate envelope, `1` stamp envelope, `2` key list envelope |
| `POST /v1/batches/stamp` | DeviceRequest, endpoint `3` | `0` stamp envelope |
| `POST /v1/logs` | DeviceRequest, endpoint `4` (customer upload) | upload counts (below) |
| `POST /v1/claims` | merchant upload, plain CBOR (below) | upload counts (below) |
| `POST /v1/batches/release` | timed-release request, plain CBOR (below) | `0` batch_id, `1` release due (epoch s) |
| `POST /v1/merchants/sync` | DeviceRequest, endpoint `5`, signed by the POS key (below) | `0` MerchantSync envelope |
| `POST /v1/admin/merchants` | sandbox only, see below | `0` merchant credential envelope |
| `POST /v1/admin/reviews/{caseId}` | sandbox only: `{0: 1}` approve, `{0: 2}` reject | `0` decision |
| `POST /v1/admin/merchants/{ref}/{pos}/limit` | sandbox only: `{0: limit kobo}` | `0` limit |
| `POST /v1/admin/merchants/{ref}/{pos}/revoke` | sandbox only: `{0: 1}` revoke, `{0: 0}` lift | `0` flag |
| `POST /v1/admin/customers/{ref}/block` | sandbox only: `{0: 1}` block, `{0: 0}` unblock | `0` flag |

Admin path IDs are hex. **Key list**: a `KeyList` message (type 9, `docs/cddl`) signed by the
root key the app ships with; phones take OffGridTap keys only from it and refuse a list older
than the one they hold. Sandbox signs it with a local root (gitignored, next to the issuer
keys) and re-signs with a higher version whenever the issuer keys change. Production refuses to
start until the offline-root signing exists.

## Payloads

**Enrol (`1`)**, device_id = 16 zero bytes, signed by the key being enrolled:
`0` partner customer token (bytes, from the partner's own login) · `1` device key attestation
chain (array of DER certificates, leaf first; required in `REQUIRED` mode, must attest exactly
key `2`) · `2` device public key (65 B, always) · `3` integrity token (bytes).
The attestation challenge of the device key must be this request's nonce.

**Request batch (`2`)**: `0` request ID (16 B, idempotency key: a retry with the same ID returns
the same batch and never places a second hold) · `1` amount wanted offline (kobo) · `2` keys:
array of `{0: public key (65 B), 1: attestation chain (array of DER, REQUIRED mode)}` in order,
pk1 … pkn · `3` integrity token. Every key's attestation challenge must be this request's nonce.

**Refresh stamp (`3`)**: `0` batch ID · `1` integrity token. Refused with `HOLD_NOT_ACTIVE` unless
the partner reports the hold active, nothing released, and lasting past batch expiry + claim
window.

**Order on a real phone:** get a nonce first (`Platform.challenge()`), then create the keys with
that nonce as their attestation challenge (`SingleUseKeys.create(alias, n, challenge)`), then
send the request with the same nonce. `CustomerWallet.refill` follows this order. A retry with the
same request ID needs a fresh nonce; the platform returns the stored batch before checking keys.
After a failed request, start over with new keys and a new request ID (in REQUIRED mode the old
keys' challenge no longer matches).

**Upload log (`4`)**, customer: `0` bundle (certificate, stamp, every entry 1..j) · `1` array of
acceptance records the phone holds. Only the device that received the batch may upload it
(`NOT_YOUR_BATCH`). PENDING entries are stored but are never claims.

**Merchant claims** (`POST /v1/claims`): plain CBOR map `0` → array of `{0: bundle, 1: acceptance}`.
Unsigned on purpose: every acceptance must be signed by a registered, unrevoked POS key over
exactly that entry, and replaying an upload changes nothing. One bad claim is counted as refused
without failing the others.

**Upload counts**: `0` new claims · `1` duplicates (already claimed) · `2` refused (proves
nothing: unknown or wrong POS key, wrong entry hash, not a payment, bad bundle) · `3` conflict
seen (0/1).

How a claim is decided (the platform trusts nothing the phone computed):
1. The certificate must be byte-for-byte the one issued for that batch (`BAD_CERTIFICATE`).
2. The whole log is re-verified with the merchant's checks 4–10 (`LOG_INVALID`).
3. Every entry is stored by (batch, position, body hash) and compared **at every position**. The
   first lineage seen is history 1; a different body at any position starts another history,
   and everything chained after it belongs to that history too. A conflict blocks the batch and
   the device.
4. A claim is one per (batch, entry, history): history 1 is paid from the hold, any other history
   from the loss reserve. Simultaneous uploads of the same claim create it once.
5. **Review.** A claim that is proven but needs a person starts in `REVIEW` with one open review
   case (reason in brackets). Approving validates it and queues the capture; rejecting ends it and
   the customer is never charged. A decision is final (`NOT_OPEN` on a second one).
   - Acceptance from a revoked POS key (`REVOKED_POS`).
   - **After the claim window** (`LATE`): the window ends 7 days after the batch ends (its CLOSE
     or its expiry, whichever came first), by platform time. A late claim, if approved, is paid
     from the **loss reserve**: the hold may already be released.
   - **Voided entry** (`VOIDED`): a first-history entry named in a later entry's void list. The
     customer believed it never happened, the merchant holds a real acceptance: a person
     decides. Exception: when the customer's **own** upload carries a valid acceptance for an
     entry it voided, the void is false; the claim is paid at once and the customer flagged
     (`customer_flags`, alert `VOIDED_BUT_ACCEPTED`).
   - A void seen after its entry was already claimed changes nothing for the merchant and
     raises `VOIDED_AFTER_CLAIM`. `void-alert-threshold` voids per customer in 30 days raise
     `VOID_RATE`.
6. **CLOSE.** An upload whose log ends in CLOSE on the first history closes the batch with final
   total T and queues the release of **L − T** at once. The rest stays held: accepted entries
   until captured, pending or voided entries until claimed or the claim window ends, so the
   remaining hold is always **T − captured**. A blocked batch is not closed (the timed release
   handles it); a second CLOSE upload changes nothing. After a CLOSE the customer may request a
   new batch.
7. **Claim window end.** A worker job finds batches whose window has passed (not blocked: the
   timed release handles those). It releases what is still held minus releases in flight minus
   first-history claims not yet captured (validated, in review, capture pending or dead), marks
   the window closed and closes an open batch. Unclaimed entries are never charged. If money
   stays held for claims in flight, alert `HELD_AFTER_WINDOW`.

8. **Timed release** (phone lost or away). The customer can't spend or CLOSE from another
   device; they sign in at the partner, which issues a token. `POST /v1/batches/release` with
   `{0: partner token}` blocks their open batch at once: no more stamps, so offline use stops
   within 48 h of the last one. Asking again gives the same answer. A worker job releases the
   batch **60 h after its last stamp** (48 h stamp life + 12 h merchant sync window): what is
   still held minus releases in flight minus first-history claims not yet captured
   (`HELD_AFTER_TIMED` if money stays). Batches blocked by a conflict are released on the same
   timer.
   - A first-history claim arriving **after** the timed release is paid from the loss reserve,
     and a **customer receivable** is recorded (`customer_receivables`; posted to the ledger as
     partner settlement → customer receivable when the reserve capture is confirmed). Collection
     is the partner's, out of scope. A conflicting history is never a receivable (broken
     hardware is OffGridTap's loss); a claim after the window goes to review instead (never
     charged).

9. **Reconciliation** (hourly, worker-gated). Repairs only what is safe to repeat, reports the
   rest:
   - a hold at the partner older than `reconcile-grace-seconds` (1 h) that no batch uses (issuing
     failed and its release was lost) is released with release ID `orphan-<hold ref>`
     (`ORPHAN_HOLD_RELEASED`);
   - a release that died because the bank was unavailable is queued again (idempotent by its ID);
   - for each batch whose hold is not long expired and has no capture or release in flight, the
     bank's hold (amount, captured, released) is compared with the ledger; any difference raises
     `RECON_MISMATCH` and is **not** corrected automatically (the ledger records only what the
     bank confirmed). Partner unreachable → `RECON_INCOMPLETE`.

   Partner adapters must therefore list the holds OffGridTap placed (`holdsPlacedBefore`).

10. **Merchant windows and limits.** Every acceptance names the `sync_seq` it was made under.
   - A sequence the platform never issued to that POS → claim refused.
   - Claims are summed per (merchant, POS, sequence) against the **limit stored with that
     sync**, never the current setting.
   - A merchant upload whose bundle stamp was issued after the POS's next sync can't belong to
     the window it names (`MISLABELLED_WINDOW`).
   - Over the limit or mislabelled: the merchant is flagged (`merchant_flags`, alert) for
     revocation review. A reserve-funded claim (conflict, or after a timed release) goes to
     review (`OVER_LIMIT`); a hold-funded one is paid (the customer's money, approved by the
     customer).

**Merchant sync (`5`)**: DeviceRequest with `device_id` = POS ID, signed by the POS key in the
registry, over a fresh `/v1/challenge` nonce; payload `{0: merchant_ref}` and nothing else (no
account, no limit). Refused: unknown POS (`UNKNOWN_DEVICE`), bad signature, used nonce, revoked
(`MERCHANT_REVOKED`). The answer (type 10, signed by the sync key) carries server time, the
echoed nonce, the next sync sequence, the offline limit for the window, the block list, the
signed key list and a renewed 72 h credential. The phone uses it only if it chains to its root,
echoes its nonce, names its POS and has a higher sequence; otherwise nothing changes and the
POS goes stale 12 h after its last good sync.

**Block list**: batch IDs of blocked batches (conflict, timed release, blocked customer) and
customer refs of blocked customers. An entry drops out 49 h after the batch's last stamp (48 h
stamp life + 1 h margin): a blocked batch gets no new stamp, so it can't be used offline after.

**Limits**: per POS, default ₦50,000, ₦20,000–₦100,000, set by the admin call. Setting a limit,
lifting a revocation or registering a POS is refused (`RESERVE_COVER_EXCEEDED`) if total active
limits would exceed the reserve hold's outstanding amount at the bank (Model C: the reserve is
exposed only to broken hardware and late claims, which the limits bound).

**Admin merchant (sandbox)**: plain CBOR map `0` merchant_ref (16 B) · `1` pos_id (16 B) · `2` POS
public key (65 B) · `3` display name (UTF-8 bytes) · `4` settlement account (optional, UTF-8).
Registers the POS key; payouts go to that registered account only, set here and never from a
phone. Re-provisioning replaces the key and name, keeps the account and never lifts a
revocation (`MERCHANT_REVOKED`). Disabled in production; real onboarding (attested POS key,
partner-vouched account) is deferred.

**Blocked customer**: no new batches (`BLOCKED`), open batches blocked (so the timed release
returns the money), named on block lists while any of their batches is usable offline.

## Error codes

`MALFORMED`, `BAD_SIGNATURE`, `UNKNOWN_DEVICE`, `NONCE_INVALID` (unknown, used or expired),
`WRONG_ENDPOINT`, `ATTESTATION_FAILED`, `INTEGRITY_FAILED`, `PARTNER_REFUSED` (no hold),
`PARTNER_UNAVAILABLE`, `BATCH_ALREADY_OPEN`, `REQUEST_IN_PROGRESS`, `NO_SUCH_BATCH`,
`HOLD_NOT_ACTIVE`, `NOT_AVAILABLE` (sandbox-only call in production), `BAD_CERTIFICATE`,
`LOG_INVALID`, `NOT_YOUR_BATCH`, `NOT_OPEN` (review case unknown or already resolved),
`MERCHANT_REVOKED`, `BLOCKED` (customer or device blocked), `LIMIT_OUT_OF_RANGE`,
`RESERVE_COVER_EXCEEDED`, `NO_SUCH_MERCHANT`, `NO_SUCH_CUSTOMER`.
