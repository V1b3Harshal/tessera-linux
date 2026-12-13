plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * The MCP bridge and the tools it exposes: the socket and its admission, the tool registry and
 * the policy that decides what may run without asking. It drives the container and the labs, and
 * knows nothing about the launcher's screens; the app supplies the host and starts it.
 */
android {
    namespace = "com.daryan.tessera.agent"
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
    // The bridge's public surface speaks core models and the container host it drives.
    api(project(":core"))
    api(project(":container"))
    // The lab tools call the phone-side runners; nothing public exposes them.
    implementation(project(":labs"))

    implementation(libs.kotlinx.serialization.json)
    // A session's terminal handle is the emulator's own type (sessions.list, sessions.window).
    implementation(libs.termux.terminal.emulator)

    testImplementation(libs.junit)
    // android.jar's org.json stubs throw in unit tests; this is the real thing.
    testImplementation(libs.org.json)
}
