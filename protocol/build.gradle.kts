// Shared protocol library: used by the backend and by the Android SDKs.
// Java 11, no runtime dependencies: see the root build.gradle.kts.

dependencies {
    // Test-only: reads and writes the JSON test vectors. Never shipped.
    testImplementation("com.google.code.gson:gson:2.11.0")
}

val vectorsDir = rootProject.file("test-vectors")

tasks.test {
    systemProperty("vectorsDir", vectorsDir.absolutePath)
}

// Writes test-vectors/*.json. Run only when the protocol changes; the committed files are the
// contract other implementations (the Kotlin SDKs) are tested against.
tasks.register<JavaExec>("generateVectors") {
    group = "verification"
    description = "Regenerates the committed protocol test vectors."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.offgridtap.protocol.verify.VectorGenerator")
    args(vectorsDir.absolutePath)
}
