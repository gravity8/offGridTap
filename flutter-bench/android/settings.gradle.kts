pluginManagement {
    val flutterSdkPath =
        run {
            val properties = java.util.Properties()
            file("local.properties").inputStream().use { properties.load(it) }
            val flutterSdkPath = properties.getProperty("flutter.sdk")
            require(flutterSdkPath != null) { "flutter.sdk not set in local.properties" }
            flutterSdkPath
        }

    includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "9.3.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
}

include(":app")

// Consume the OffGridTap shipped modules (phone-core → protocol) straight from the repo, so the
// app uses the one Java implementation of the protocol, never a Dart/Kotlin copy. No publishing.
includeBuild("../../") {
    dependencySubstitution {
        substitute(module("com.offgridtap:phone-core")).using(project(":phone-core"))
        substitute(module("com.offgridtap:protocol")).using(project(":protocol"))
    }
}
