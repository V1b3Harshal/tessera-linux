plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Everything that runs Linux: the engines and their launch plans, sessions and their lifecycle,
 * installs and the store, the X11 server's own side, and the phone-facing helpers a session
 * needs (notifications, media controls, USB, backups). No launcher screens.
 */
android {
    namespace = "com.daryan.tessera.container"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // PrivilegedService: Shizuku starts it and hands the app the binder.
        aidl = true
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    api(project(":core"))
    implementation(project(":lorie"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.termux.terminal.emulator)
    implementation(libs.termux.terminal.view)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    // android.jar's org.json stubs throw in unit tests; this is the real thing.
    testImplementation(libs.org.json)
    // .tar.xz theme archives (Linux themes are mostly shared that way).
    implementation(libs.xz)
}
