// Phone logic shared by the simulator and the Android SDKs: customer wallet, merchant terminal,
// NFC state machines. Every platform dependency (Keystore, storage, HTTP, clock) sits behind an
// interface. Java 11, no external runtime dependencies: see the root build.gradle.kts.

dependencies {
    "api"(project(":protocol"))
}
