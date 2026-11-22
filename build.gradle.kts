// Shared build rules. `protocol` and `phone-core` ship inside partner apps (via the Android
// SDKs), so they must stay Android-compatible: Java 11 API only and no external runtime
// dependencies. `simulator` is a dev tool and only follows the Java 11 rule.

subprojects {
    apply(plugin = "java-library")

    repositories {
        mavenCentral()
    }

    dependencies {
        "testImplementation"(platform("org.junit:junit-bom:5.11.3"))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile>().configureEach {
        // Compiles against the Java 11 API, so any JDK 17+ API is a build error.
        options.release.set(11)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}

// Supply-chain rule: shipped modules have no external runtime dependencies at all
// (depending on another module of this build is fine).
listOf("protocol", "phone-core").forEach { name ->
    project(":$name") {
        // A coordinate (com.offgridtap:<name>:0.1) so the Flutter test bench can consume the
        // shipped modules through a composite build, without publishing. Set only here, so the
        // backend modules' jar names (e.g. platform.jar) are unchanged.
        group = "com.offgridtap"
        version = "0.1"

        val checkNoRuntimeDependencies by tasks.registering {
            group = "verification"
            description = "Fails if this module gains an external runtime dependency."
            val runtime = configurations.named("runtimeClasspath")
            doLast {
                val external = runtime.get().incoming.resolutionResult.allComponents
                    .map { it.id }
                    .filterIsInstance<org.gradle.api.artifacts.component.ModuleComponentIdentifier>()
                    .map { it.displayName }
                if (external.isNotEmpty()) {
                    throw GradleException("$name must have no external runtime dependencies, found: $external")
                }
            }
        }
        tasks.named("check") {
            dependsOn(checkNoRuntimeDependencies)
        }
    }
}
