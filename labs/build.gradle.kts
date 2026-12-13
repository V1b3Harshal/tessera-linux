plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * The Labs screens and the phone-side work behind them: the tools an agent (or the user) drives
 * to change Android itself — debloating, intents, watchers, accessibility, Wi-Fi backups — and
 * the shared UI kit they draw with (`ui/Icons.kt`, `ui/common/`), which the launcher uses too.
 * Its own module because the agent's tool set speaks to it, and neither should drag the launcher.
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

    buildFeatures {
        compose = true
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
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
