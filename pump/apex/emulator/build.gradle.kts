plugins {
    alias(libs.plugins.android.library)
    id("android-module-dependencies")
    id("test-module-dependencies")
    id("jacoco-module-dependencies")
}

android {
    namespace = "app.aaps.pump.apex.emulator"
}

dependencies {
    implementation(project(":core:interfaces"))
    // The link the driver talks through and the frame CRC; the frames themselves are built here, from the protocol documents.
    implementation(project(":pump:apex"))

    testImplementation(project(":shared:tests"))
}
