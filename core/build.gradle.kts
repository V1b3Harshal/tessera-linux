plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Models and ports the container, the agent and the UI all speak: the permission manifest a
 * launch is built from, the windows and session states they report, and the file formats both
 * sides read. No Android UI, no Compose, no app resources.
 */
android {
    namespace = "com.daryan.tessera.core"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    // TerminalSettings: the terminal's palette is the emulator's own colour table.
    implementation(libs.termux.terminal.emulator)
    // TerminalSettings exposes its style as a StateFlow, so consumers see coroutines too.
    api(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
