plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * The phone-side work behind Labs: the tools an agent (or the user) drives to change Android
 * itself — debloating, intents, watchers, accessibility, Wi-Fi backups, device info, the log —
 * with no Compose and no screens. The screens that drive it live in `:app`, so a headless client
 * (the `:agent` MCP bridge) can depend on this module without dragging a UI toolkit in.
 */
android {
    namespace = "com.daryan.tessera.labs"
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
    api(project(":core"))
    implementation(project(":container"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    // android.jar's org.json stubs throw in unit tests; this is the real thing.
    testImplementation(libs.org.json)
}
