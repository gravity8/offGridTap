// Dev tool: software phones, a fake platform and simulated NFC. Not shipped.

plugins {
    application
}

dependencies {
    implementation(project(":phone-core"))
}

application {
    mainClass.set("com.offgridtap.simulator.Main")
    applicationName = "sim"
}
