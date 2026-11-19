# OffGridTap protocol, version 1 (DRAFT)

The message schemas are in [`cddl/offgridtap.cddl`](cddl/offgridtap.cddl). This document covers
what CDDL can't express: how bytes are hashed and signed, the exchange, and the checks.
Encoding rules are in `CLAUDE.md` ("Encoding") and are not repeated here. Threats and the
controls for them are in [threat-model.md](threat-model.md).

## Bytes, hashes and signatures

- Every signed message is a `signed` envelope: `[body: bstr, sig: bstr(64)]`.
- **Signature** = ECDSA P-256 / SHA-256 over the exact `body` bytes as received, raw `r||s`.
- **Low-S only.** ECDSA signatures are malleable: if `(r, s)` is valid, so is `(r, n − s)`, and
  anyone holding a message can make that second envelope without the key. Every signer
  normalizes `s` to `min(s, n − s)` before storing or sending (Android Keystore and cloud KMS
  don't do this for you). Every decoder rejects `s > n/2`, and `r` or `s` outside `[1, n − 1]`,
  as non-canonical, alongside the CBOR checks. With this rule each body has exactly one valid
  envelope per signature.
- **Hash of a message** = SHA-256 over the stored envelope bytes as received (body and
  signature together).
- Receivers keep every envelope exactly as received and never re-encode to hash or verify.
- The decoder checks both layers are canonical: the envelope array and the map inside `body`.
- Every body starts with key `0` (message type) and key `1` (version). A signature made for one
  message type can therefore never be valid as another.

Who signs what:

| Message | Signed by |
|---|---|
| Batch certificate | OffGridTap **batch key** (KMS), named by `issuer_key_id` |
| Freshness stamp | OffGridTap **stamp key** (KMS), named by `issuer_key_id` |
| Merchant credential | OffGridTap **merchant key** (KMS), named by `issuer_key_id` |
| Payment request, acceptance record | The POS key named in that POS's merchant credential |
| Log entry j | Key j from the batch certificate (`pk[j-1]`) |

The three OffGridTap keys are separate so one leak doesn't compromise the others. Verifiers
hold a **trusted-key list**: key ID → (public key, purpose, revoked?). A signature only counts
if the key's purpose matches the message type and the key isn't revoked. Merchant phones
download the list at every sync, so a revocation reaches every merchant within the 12 h sync
window.

**Environments are separate.** Sandbox and production use different OffGridTap keys and
different trusted-key lists. A sandbox-signed certificate, stamp or credential can never verify
in production, and the reverse.

Hash chain: entry 1's `prev_hash` = hash of the certificate envelope. Entry j's `prev_hash` =
hash of entry j−1's envelope. The acceptance record's `entry_hash` = hash of entry j's envelope.

## Trusted time

No phone's wall clock is trusted for a decision: a merchant could set the date back after
syncing to accept expired batches.

- **now** = server time received at the last sync + (`SystemClock.elapsedRealtime()` now −
  `elapsedRealtime` at that sync). The monotonic clock can't be changed by the user.
- A reboot resets the monotonic clock, so after a reboot a phone has no trusted time until it
  syncs again. A reboot is detected by a changed boot count (`Settings.Global.BOOT_COUNT`),
  recorded at sync, not just by the monotonic clock going backwards (a long uptime after a
  reboot could otherwise look valid). A merchant can't accept offline until then; a customer phone can't check
  merchant credentials (tap 1) until then. Acceptable given the 12 h sync window.
- The library never reads a clock. Callers pass `now` in.
- An entry's `time` field is phone wall-clock time, information only, never used for a decision.

## The exchange (two taps)

**Tap 1** — merchant → customer: `payment-request-message` (merchant credential + signed
request). The field then drops. The customer's phone checks:

1. The credential is signed by a trusted, unrevoked OffGridTap merchant key.
2. The credential hasn't expired (`now < expires_at`; credentials last at most 30 days, so a
   revoked merchant stops working on customer phones within 30 days even though customer
   phones carry no merchant block list).
3. The request is signed by the credential's POS key and names the same merchant and POS.
4. The amount fits (`L − running_total ≥ amount`) and an unused PAY key is left (`j < n`).

It then shows the verified merchant name and amount and asks for the device PIN or strong
biometric.

**Tap 2** — customer → merchant: `payment-bundle` (certificate, latest stamp, entries 1..j).
Entry j is saved as PENDING before it is sent. The merchant runs its request rules and the
checks below, then returns a signed `acceptance-record`.

**The customer phone verifies the acceptance before marking entry j ACCEPTED:**

1. Signed by the POS key from the credential verified in tap 1.
2. `entry_hash` = hash of its own stored entry j; `batch_id` and `entry_no` match.
3. `merchant_ref` and `pos_id` match the credential.

Anything else leaves entry j PENDING, so it is named in the next void list. Without this check,
any garbage reply would mark the entry ACCEPTED, the customer would upload a worthless claim,
and the entry would escape the next void list.

If tap 2 fails after signing, the customer phone re-sends the **same** entry j while the
request is open; it never signs a different one.

## Merchant request rules

The merchant phone tracks every request it issues: request ID → (amount, nonce, state, stored
acceptance record if any).

1. A request accepts **at most one** entry.
2. An entry for a request that isn't open (unknown, expired or cancelled) is declined.
3. **Re-sends are idempotent.** If the customer re-sends the same entry j (identical envelope
   bytes) for a request the merchant already accepted — because the acceptance never arrived —
   the merchant returns the **stored** acceptance record. It doesn't decline it as a duplicate
   and doesn't count it again against its offline limit (check 12). Otherwise a dropped
   acceptance becomes a torn payment even though the merchant has the money.
4. A different entry offered for an already-accepted request is declined.

## Merchant checks (all offline; any failure = decline)

| # | Check | Fields |
|---|---|---|
| 1 | Certificate signature valid with a trusted, unrevoked batch key; version supported | cert envelope, 1, 10 |
| 2 | `now < expires_at`; stamp for this batch, valid signature from a trusted, unrevoked stamp key, `now − stamped_at` ≤ 48 h; merchant has trusted time and synced ≤ 12 h ago | cert 9; stamp 2–4 |
| 3 | Customer and batch not on block list (a device is blocked by blocking its customer's batches; the certificate carries no device ID) | cert 2, 3 |
| 4 | Entries numbered 1..j, no gaps, j ≤ n; **every PAY has `entry_no` < n** (key n is reserved for CLOSE) | entry 3, 5; cert 7 |
| 5 | Entry i signature valid (low-S) under `pk[i-1]` | entry envelope; cert 7 |
| 6 | Every `prev_hash` matches; entry 1 links to the certificate | entry 4 |
| 7 | No entry after a CLOSE | entry 5 |
| 8 | PAY amount > 0, CLOSE amount = 0; `running_total[i] = running_total[i-1] + amount[i]` (with `running_total[0] = 0`) | entry 6, 7 |
| 9 | New `running_total` ≤ L | entry 7; cert 6 |
| 10 | Each void list names only earlier entries, ascending, no duplicates, and changes no total | entry 8 |
| 11 | Entry j is PAY, for an open request (see request rules), and names this merchant, POS, request ID, nonce and exactly the requested amount | entry 5, 6, 10–13 |
| 12 | Accepting stays within this merchant's offline acceptance limit | merchant state |

Checks 3, 11 and 12 need merchant-side state (block list, open requests, acceptance totals), so
the library takes them as inputs; it does no I/O and reads no clock of its own.

Whether a voided entry was ever accepted can't be known offline, so it is a backend check, not
a merchant check (see below).

## Backend checks at settlement

The backend re-runs every merchant check on every upload, then:

- **One claim per `(batch_id, entry_no)`.** Envelopes with identical body bytes are the same
  entry: deduplicate, pay once.
- **Conflicting entries = two different *body* bytes at the same `(batch_id, entry_no)`.** Only
  that proves broken hardware: pay both good-faith merchants from the loss reserve, block the
  device. Differing signatures over the same body are never a conflict (and can't occur, given
  low-S).
- **Acceptance records** must be signed by the named merchant's enrolled, unrevoked POS key and
  cover the exact entry hash; otherwise rejected (revoked credential → review). Their
  `sync_seq` must be one the platform issued to that POS; claims are summed per sequence against
  the limit that sync carried (over the limit: merchant flagged; reserve-funded claim → review).
- **Customer-side PENDING entries are never claims.**
- **Voided entries.** A merchant claim for an entry the customer later voided goes to manual
  review; the customer isn't charged until resolved — **except** when the customer's own upload
  contains a valid acceptance record for the entry it voided. Then the void was false: pay the
  merchant automatically and flag the customer.
- **Void-rate alert** on customers with unusually many voided entries (modified SDK voiding
  accepted payments to push honest merchants into review).

## Rules the customer SDK follows

- The last key (`pk[n-1]`) is kept back for CLOSE: a PAY never uses entry number n, so the phone
  can always close. Merchants enforce this (check 4). This drops the earlier design's exception
  for a payment that uses up the batch exactly: the customer simply has one fewer payment.
- PENDING entries still count against L. The next entry's void list names every pending entry
  since the last accepted one.
- Only a verified acceptance record marks an entry ACCEPTED (see tap 2).
- One lock around "build entry → sign → normalize to low-S → save PENDING".
- If the app dies after the hardware signed but before the save, the key is spent and no entry
  exists. The next signature attempt finds the key used and the batch stops offline use
  (BROKEN); the held money comes back through the timed release. No entry was sent, so no
  merchant can claim it. (Chosen over a separate "about to sign" record, which can't recover the
  signature either.)
- A signed entry never re-signed: a repeated approve for the same request returns the stored entry.

## Keys and merchant sync

- **Root of trust.** Each app and SDK build ships one OffGridTap root public key (and its key ID)
  per environment. Phones accept OffGridTap keys (purposes batch, stamp, merchant, sync) only
  from a **key list** (type 9) signed by that root. `list_version` only grows; a phone refuses
  a list older than the one it holds. Rotating or revoking a key is a new signed list. The root
  signs nothing else and stays offline.
- **Merchant sync.** The POS signs a `DeviceRequest` (endpoint 5, `device_id` = POS ID) over a
  fresh platform nonce. The answer (type 10) is signed by a sync key from the embedded key list
  and carries server time (the POS's trusted time), the echoed nonce, a per-POS sync sequence,
  the offline limit for the window, the block list and a renewed credential. The POS rejects it
  unless it echoes its nonce, names its POS and carries a higher sequence.
- **Acceptance records** carry `sync_seq` (field 8): the sync whose limit the acceptance counts
  against. The platform sums claims per sequence against the limit that sync carried.
- **Merchant credentials** last at most **72 h** and are renewed at every sync, so customer phones
  stop accepting a revoked merchant within 72 h.

## Decided

- **No session encryption in v1 (ECDH dropped).** Integrity comes from the signatures. Replay is
  blocked because each entry is tied to one merchant, POS, request ID and nonce. Encryption would
  only protect against eavesdroppers within a few centimetres; it wouldn't hide earlier payments
  from the next merchant, which is the real privacy cost, because that merchant must read the
  log to verify it. Revisit if a pilot shows a real eavesdropping threat.

## NFC transport

The customer phone emulates a card (Android HCE, `HostApduService`); the merchant phone is the
reader (`IsoDep`). Only the reader sends commands; the card only answers. Short APDUs only
(ISO 7816-4): command data ≤ 255 bytes, response data ≤ 256 bytes, so every message is split
into chunks. Chunks carry no integrity of their own: the reassembled message is strictly decoded
and every signature checked, so a corrupted chunk can only cause a decline.

**AID:** `F0 4F 47 54 01` (proprietary range `F`, "OGT", transport version 1). Registered by
the customer SDK in the "other" category. Placeholder until we decide whether to register a RID.

**Commands** (CLA `80` = proprietary, except SELECT):

| Command | Bytes | Card answers |
|---|---|---|
| SELECT | `00 A4 04 00 05 F04F475401 00` | `01` (version) + state + `90 00`. State `01` = ready for a request (tap 1). State `02` + request_id (16 bytes) = a signed entry is ready for that request (tap 2). |
| PUT chunk | `80 20 P1 P2 Lc data` | `90 00`, or an error status |
| GET chunk | `80 30 P1 P2 00` | `flags` + chunk data + `90 00`. `flags` bit 0 = last chunk |

- **P1** = message kind, with bit 7 set on the last chunk of a PUT. Kinds: `01` payment request
  message (tap 1, reader → card), `02` payment bundle (tap 2, card → reader), `03` acceptance
  record (tap 2, reader → card).
- **P2** = chunk index, from 0, consecutive. At most 256 chunks; a message is at most 16 KiB.
- **Chunk size:** up to 255 data bytes (default). A smaller size can be configured if device
  tests show a reader needs it; both sides accept any size ≤ 255.
- **Retries:** the same index with identical bytes is acknowledged again and changes nothing (a
  reader that lost an answer can resend). A different chunk at an already-used index, a skipped
  index, or anything after the last chunk is refused, and the transfer restarts from SELECT.

**Status words:** `90 00` ok · `67 00` wrong length · `6A 86` bad P1/P2 · `6D 00` unknown
instruction · `6E 00` unknown class · `69 85` wrong state or out-of-order chunk · `6A 84`
message too large · `69 84` the request or acceptance record failed the customer's checks.

**Tap 1:** SELECT → PUT kind `01` chunks. The card verifies the request on the last chunk and
answers `90 00` (shown to the customer, who is asked for PIN or biometric) or `69 84` (refused).
A request may arrive while an earlier signed entry is still waiting (state `02`): it replaces
it, and the earlier entry is voided by the next one. A retried last chunk gets the same answer.

**Lost answers:** if the answer to the last acceptance PUT is lost, the customer phone already
holds the verified acceptance; the merchant sees "paid, unconfirmed" and a retry finds nothing
waiting. If the acceptance never reached the card, the entry stays PENDING and the next tap 2
re-sends it and gets the stored acceptance.

**Tap 2:** SELECT (state `02` + request_id) → GET kind `02` chunks until `flags` bit 0 → reader
runs its checks → PUT kind `03` chunks of the acceptance record. The card answers the last PUT
`90 00` if the acceptance passes its checks (entry marked ACCEPTED), `69 84` otherwise (entry
stays PENDING). The merchant's sale is complete once it has accepted, whatever the card answers.

## Open

- **Telling the customer why the merchant declined.** v1 sends nothing; the customer phone sees
  no acceptance and keeps the entry PENDING. A decline message with a stable reason code is a
  candidate for v1.1.
