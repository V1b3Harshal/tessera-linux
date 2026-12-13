import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * The release key: from keystore.properties at the top of the project (storeFile, storePassword,
 * keyAlias, keyPassword; never committed), or from TESSERA_KEYSTORE, TESSERA_KEYSTORE_PASSWORD, TESSERA_KEY_ALIAS
 * and TESSERA_KEY_PASSWORD in the environment (CI). Null when neither is there.
 */
val releaseKey: Map<String, String>? = run {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        val p = Properties().apply { file.inputStream().use(::load) }
        listOf("storeFile", "storePassword", "keyAlias", "keyPassword").associateWith { p.getProperty(it).orEmpty() }
    } else {
        System.getenv("TESSERA_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { store ->
            mapOf(
                "storeFile" to store,
                "storePassword" to System.getenv("TESSERA_KEYSTORE_PASSWORD").orEmpty(),
                "keyAlias" to System.getenv("TESSERA_KEY_ALIAS").orEmpty(),
                "keyPassword" to System.getenv("TESSERA_KEY_PASSWORD").orEmpty(),
            )
        }
    }
}

android {
    namespace = "com.daryan.tessera"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.daryan.tessera"
        // 26, not 24: sessions and stores already use java.nio.file and the timed Process
        // APIs, which do not exist below Android 8 and crashed there on first use.
        minSdk = 26
        // Deliberately 28: from 29 on, SELinux forbids exec() of files in the app's data dir,
        // which is where the rootfs lives. Same trade-off as Termux; blocks Play Store, not F-Droid.
        targetSdk = 28
        versionCode = 31
        versionName = "0.16.0"

        // The nightly androidTest job drives the real app through androidx.test.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=none" } }
    }

    signingConfigs {
        if (releaseKey != null) {
            create("release") {
                storeFile = rootProject.file(releaseKey.getValue("storeFile"))
                storePassword = releaseKey.getValue("storePassword")
                keyAlias = releaseKey.getValue("keyAlias")
                keyPassword = releaseKey.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Without a release key, the debug key: it still installs over a debug build (same
            // signature, data kept), and isn't debuggable, which makes Compose much smoother.
            // F-Droid signs what it builds itself: -Ptessera.unsigned leaves the APK unsigned.
            signingConfig = when {
                project.hasProperty("tessera.unsigned") -> null
                else -> signingConfigs.findByName("release")
            }
        }
        // A release build with the debug key, for trying performance on a phone that has a debug
        // build installed: it installs over it (data kept) and isn't debuggable, like a release.
        create("profile") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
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

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    // xkb keyboard data for the X server, staged by scripts/x11/build-native.sh.
    sourceSets.getByName("main").assets.directories.add(rootProject.file("build/x11/assets").path)
    // The GPU driver (Mesa Turnip + Zink), staged by scripts/gpu/build-mesa.sh; optional.
    sourceSets.getByName("main").assets.directories.add(rootProject.file("build/gpu/assets").path)
    // The USB bridge's guest half (libusb + shim), staged by scripts/usb/build-usb.sh; optional.
    sourceSets.getByName("main").assets.directories.add(rootProject.file("build/usb/assets").path)
    // The theme pack for Linux apps (adw-gtk3), staged by scripts/theme/build-theme.sh; optional.
    sourceSets.getByName("main").assets.directories.add(rootProject.file("build/theme/assets").path)

    packaging {
        // proot & friends ship as lib*.so and must exist as real files in nativeLibraryDir
        jniLibs { useLegacyPackaging = true }
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    debugImplementation(libs.compose.ui.tooling)

    // Running a command as root or adb's shell when su isn't there (Privilege).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    implementation(libs.haze)
    implementation(libs.haze.blur.materials)
    implementation(libs.kotlinx.serialization.json)
    // .tar.xz theme archives (Linux themes are mostly shared that way).
    implementation(libs.xz)
    implementation(project(":core"))
    implementation(project(":container"))
    implementation(project(":labs"))
    implementation(project(":agent"))
    implementation(project(":lorie"))
    implementation(libs.termux.terminal.view)
    implementation(libs.termux.terminal.emulator)

    testImplementation(libs.junit)
    // android.jar's org.json stubs throw in unit tests; this is the real thing.
    testImplementation(libs.org.json)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// A release APK must carry a real release key. The debug key is allowed only for the `profile`
// variant (and for CI without secrets), so a debug-signed "release" can never be mistaken for an
// official build or silently install over one. F-Droid passes -Ptessera.unsigned and signs itself.
gradle.taskGraph.whenReady {
    val wantsRelease = allTasks.any { it.name == "assembleRelease" || it.name == "bundleRelease" }
    if (wantsRelease && releaseKey == null && !project.hasProperty("tessera.unsigned")) {
        throw GradleException(
            "Release build has no signing key. Add keystore.properties or TESSERA_KEYSTORE* env vars, " +
                "pass -Ptessera.unsigned (F-Droid signs itself), or build :assembleProfile for a " +
                "debug-key local install.",
        )
    }
}
