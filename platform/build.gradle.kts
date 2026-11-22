// The OffGridTap backend. Backend only: Java 21, never a dependency of the shipped modules.

plugins {
    id("org.springframework.boot") version "4.1.2"
}

repositories {
    // Google's Maven repo hosts com.android.keyattestation.
    google()
}

dependencies {
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    implementation(project(":protocol"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // Health checks for the host: /actuator/health{,/liveness,/readiness} only (application.yml).
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
    implementation("com.android.keyattestation:keyattestation:0.4")

    testImplementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    // Integration tests run the mock bank and drive the platform with the simulator's phones.
    testImplementation(project(":mock-partner"))
    testImplementation(project(":simulator"))
    testImplementation(project(":phone-core"))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

tasks.withType<Test>().configureEach {
    // Not UTC on purpose: a time-zone bug in SQL parameters only shows when the JVM's zone
    // differs from the database's. Lagos is also where this runs.
    systemProperty("user.timezone", "Africa/Lagos")
    // Testcontainers on Colima (see CLAUDE.md).
    val colimaSocket = file("${System.getProperty("user.home")}/.colima/default/docker.sock")
    if (System.getenv("DOCKER_HOST") == null && colimaSocket.exists()) {
        environment("DOCKER_HOST", "unix://${colimaSocket.absolutePath}")
        environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
    }
}
