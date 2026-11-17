# OffGridTap platform API, v1 (Phase 2: issuing)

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
| `GET /v1/keys` | — | `0` server time, `1` trusted-key list |
| `POST /v1/devices` | DeviceRequest, endpoint `1` (enrol) | `0` device_id, `1` customer_ref |
| `POST /v1/batches` | DeviceRequest, endpoint `2` | `0` certificate envelope, `1` stamp envelope, `2` trusted-key list |
| `POST /v1/batches/stamp` | DeviceRequest, endpoint `3` | `0` stamp envelope |
| `POST /v1/admin/merchants` | sandbox only, see below | `0` merchant credential envelope |

Trusted-key list: array of maps `{0: key_id (8 B), 1: public key (65 B), 2: purpose (0 batch,
1 stamp, 2 merchant), 3: revoked (0/1)}`.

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

**Order on a real phone:** get a nonce first, then create the keys with that nonce as their
attestation challenge, then send the request with the same nonce. (`phone-core`'s `Platform`
interface creates keys before asking; the SDK must reverse that. Tracked in tasks/todo.md.)

**Admin merchant (sandbox)**: plain CBOR map `0` merchant_ref (16 B) · `1` pos_id (16 B) · `2` POS
public key (65 B) · `3` display name (UTF-8 bytes). Disabled in production; real merchant
onboarding is Phase 4.

## Error codes

`MALFORMED`, `BAD_SIGNATURE`, `UNKNOWN_DEVICE`, `NONCE_INVALID` (unknown, used or expired),
`WRONG_ENDPOINT`, `ATTESTATION_FAILED`, `INTEGRITY_FAILED`, `PARTNER_REFUSED` (no hold),
`PARTNER_UNAVAILABLE`, `BATCH_ALREADY_OPEN`, `REQUEST_IN_PROGRESS`, `NO_SUCH_BATCH`,
`HOLD_NOT_ACTIVE`, `NOT_AVAILABLE` (sandbox-only call in production).
