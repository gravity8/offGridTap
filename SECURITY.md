# Security policy

OffGridTap moves money offline, so we take security reports seriously and want to hear about
anything that could let someone pay without funds, double-spend, get paid twice, forge a message,
or learn personal data.

## Reporting a vulnerability

**Please do not open a public issue, pull request or discussion for a security problem.**

Report it privately through GitHub:

1. Go to the repository's **Security** tab.
2. Click **Report a vulnerability**.
3. Fill in the form. Only the maintainers can see it.

Please include:

- what an attacker could do, and what they need to start with (a rooted phone, a merchant
  account, network access, …);
- the affected module (`protocol`, `phone-core`, `platform`, …), file and commit;
- steps to reproduce, ideally as a failing test or a `simulator` scenario;
- any test vectors or messages (hex) that trigger it.

## What happens next

- We aim to acknowledge your report within **5 business days**.
- We will confirm whether it is a vulnerability, keep you updated while we fix it, and tell you
  when the fix is released.
- We will credit you in the advisory if you want to be credited.
- Please give us a reasonable chance to fix the problem before you disclose it publicly. We will
  agree a disclosure date with you.

## Scope

In scope:

| Area | Examples |
|---|---|
| `protocol/` | CBOR decoding, signature checks, the 12 merchant checks, NFC chunking |
| `phone-core/` | Customer wallet and merchant terminal logic, key use, local state |
| `platform/` | Issuing, attestation policy, claims engine, settlement, ledger, merchant sync, API |
| Protocol design | `docs/protocol.md`, `docs/cddl/`, `test-vectors/`: a flaw in the scheme itself |
| Build and CI | Supply-chain issues in the Gradle build, Dockerfile or GitHub workflows |

Out of scope:

- `mock-partner/` and `simulator/`: development tools that never run in production (a bug there
  is still welcome as a normal issue).
- `flutter-bench/` and `offgridtap-pay/`: test and demo apps.
- Sandbox-only stubs that are documented as such (the Play Integrity stub, simulator attestation,
  local issuer keys). The platform refuses to start with them in production.
- Denial-of-service by flooding, social engineering, and physical attacks on someone else's phone.

The threat model ([`docs/threat-model.md`](docs/threat-model.md)) lists the attacks we already
design against. A way around any of its controls is in scope.

## Testing rules

- Test only against your own local build or your own sandbox deployment.
- Never test against other people's phones, accounts or merchants, or against any partner bank.
- Never use real money or real customer data (BVN, NIN, account numbers).
- Stop and report as soon as you have shown the problem; do not keep or share data you reach.

## Supported versions

OffGridTap is pre-release. Only the latest commit on `main` is supported; fixes are not
backported.
