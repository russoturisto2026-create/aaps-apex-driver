plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.metro)
    alias(libs.plugins.ksp)
    id("android-module-dependencies")
    id("test-module-dependencies")
    id("jacoco-module-dependencies")
}

android {
    namespace = "app.aaps.pump.apex"
}

ksp {
    arg("room.incremental", "true")
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":core:data"))
    implementation(project(":core:interfaces"))
    implementation(project(":core:keys"))
    implementation(project(":core:objects"))
    implementation(project(":core:ui"))
    implementation(project(":core:utils"))

    // The driver's own store of what the pump said, see store/ApexDatabase.
    api(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    testImplementation(project(":shared:tests"))
    // The driver against its emulator on the JVM (T3): the emulator depends on the driver, only the tests use it.
    testImplementation(project(":pump:apex:emulator"))
    testImplementation(libs.kotlinx.coroutines.test)
    // The phone brings org.json, the JVM does not.
    testImplementation(libs.org.json.android)
    // The shared Bluetooth transport contract runs on Robolectric, a JUnit 4 runner.
    testImplementation(libs.org.robolectric)
    testRuntimeOnly(libs.org.junit.vintage.engine)

    implementation(libs.jetbrains.compose.ui.tooling.preview)
    debugImplementation(libs.jetbrains.compose.ui.tooling)
}
