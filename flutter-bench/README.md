# OffGridTap test bench (Flutter)

A Flutter app that proves the hardware the offline scheme rests on, on two Android 12+ phones:

1. **StrongBox/TEE single-use key** — signs once after auth; the second use is rejected.
2. **HCE card emulation** — this phone serves a payment-sized bundle.
3. **NFC reader + chunking** — the other phone pulls the 3 KB bundle in ≤255 B chunks and verifies it.

No Google Cloud project and no running backend are needed.

## How it's built

- **Dart is UI only** (`lib/main.dart`): buttons and a log.
- **Native Kotlin does the hardware** (`android/app/src/main/kotlin/com/offgridtap/bench/`):
  Keystore, HCE (`HostApduService`), NFC reader. These are Android-only APIs.
- **The protocol stays `phone-core` (Java)** — the Kotlin calls the real `Apdu`, `Chunks` and
  `P256` from this repo. One implementation, shared with the backend; never reimplemented.
- A `MethodChannel` (`offgridtap/bench`) bridges Dart ⇄ native.

```
Dart UI ──MethodChannel──▶ MainActivity (FlutterFragmentActivity)
                             ├─ KeystoreKeys         StrongBox single-use key
                             ├─ ReaderController     IsoDep reader → Chunks.Reassembler
                             └─ BenchHostApduService HCE card → Apdu + Chunks (runs on its own)
                             └─ com.offgridtap:phone-core  (composite build → ../../phone-core)
```

`phone-core` is consumed from the repo by a composite build (`android/settings.gradle.kts`,
`includeBuild("../../")`). The main build gives only `protocol` and `phone-core` the coordinate
`com.offgridtap:*:0.1`; backend modules are untouched.

## Already done and verified
- Shell generated (`flutter create`, Flutter 3.50.1); wiring applied (composite build,
  `minSdk = 31`, `phone-core` + `androidx.biometric` deps).
- `flutter analyze`: clean (one info: Flutter 3.50 marks `material.dart` deprecated — it still works).
- The repo builds `protocol`/`phone-core` under this app's Gradle (9.5.0) and its own (8.14.3);
  `gradle check` stays green.
- Shipped code uses no Java APIs missing on Android 12 (API 31).

**Not yet verified:** the Kotlin compile, APK build and on-device run — they need the Android SDK.

## To run
1. Install the Android SDK (Android Studio is easiest; it includes cmdline-tools), then:
   ```bash
   flutter doctor --android-licenses
   flutter doctor            # Android toolchain should be ✓
   ```
   If `ANDROID_HOME` is set to a missing folder, fix it or unset it.
2. Plug in a phone (USB debugging on), then from `flutter-bench/`:
   ```bash
   flutter run
   ```
   Install on both phones (Android 12+, NFC on, a lock screen + fingerprint enrolled).
3. Phone A: **CARD**. Phone B: **READER**. Hold them back to back.
   Phone B should log `OK — 3000 bytes in N chunks, hash matches`.
   **Key test** on either phone runs the single-use check.

## Known limit found while building this
`phone-core`'s `SingleUseKeys.sign(...)` is **synchronous**, but a single-use key with per-use auth
(`timeout 0`) can only sign *inside* a `BiometricPrompt` success callback (async). The real
Customer SDK therefore can't call `sign()` blindly; the wallet needs an async signing seam (or auth
handed in with the request). This bench does auth + sign inline in `MainActivity` to prove the
hardware. Raise it with the mobile/protocol owners before building the full SDK.
