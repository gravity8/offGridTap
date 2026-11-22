// A stand-in bank for development: places, checks, captures and releases holds over HTTP.
// Dev tool, never shipped.

plugins {
    id("org.springframework.boot") version "4.1.2"
}

dependencies {
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // Health check for the host (/actuator/health only; see PartnerTokenFilter).
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    testImplementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}
