// Shared protocol library: used by the backend and by the Android SDKs.
// Must stay Android-compatible: Java 11 API only, no frameworks, no runtime dependencies.
plugins {
    `java-library`
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Test-only: reads and writes the JSON test vectors. Never shipped.
    testImplementation("com.google.code.gson:gson:2.11.0")
}

tasks.withType<JavaCompile>().configureEach {
    // Compiles against the Java 11 API, so any JDK 17+ API is a build error.
    options.release.set(11)
}

val vectorsDir = rootProject.file("test-vectors")

tasks.test {
    useJUnitPlatform()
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

// Supply-chain rule: the protocol library ships with no runtime dependencies at all.
val checkNoRuntimeDependencies by tasks.registering {
    group = "verification"
    description = "Fails if the protocol library gains a runtime dependency."
    val runtime = configurations.runtimeClasspath
    doLast {
        val deps = runtime.get().resolvedConfiguration.resolvedArtifacts.map { it.moduleVersion.id.toString() }
        if (deps.isNotEmpty()) {
            throw GradleException("protocol must have no runtime dependencies, found: $deps")
        }
    }
}

tasks.named("check") {
    dependsOn(checkNoRuntimeDependencies)
}
