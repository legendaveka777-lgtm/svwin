import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "su.svwin"
    compileSdk = 36

    defaultConfig {
        applicationId = "su.svwin"
        minSdk = 24
        targetSdk = 36
        versionCode = 23
        versionName = "1.5.4"

        // Release ships arm64-v8a only (libsvwin_jni.so is built for it); the
        // debug build additionally packages x86_64 for the emulator.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        debug {
            ndk {
                abiFilters += "x86_64"
            }
            // Measurement-only switch (`-PsvwinMinify`): builds the debuggable
            // APK with the release shrinker so the emulator PSS of the shipped
            // code shape can be compared with the unminified debug one. Off by
            // default: normal debug builds keep fast incremental iterations.
            if (providers.gradleProperty("svwinMinify").isPresent) {
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro",
                )
            }
        }
        release {
            // docs/design/ui.md §8.1: R8 full mode and resource shrinking are
            // part of the release build. Without them the APK carries every
            // AndroidX/Compose class, and the phone pays for it in .dex/.vdex
            // pages and class metadata (Code PSS ~22 MiB at HOME).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // android.util.Log is a stub in local unit tests; returning defaults keeps
        // error paths (e.g. a corrupt settings file) testable on the JVM.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Kotlin side of rustls-platform-verifier: the native core calls into it
    // to validate TLS certificates against the Android trust store.
    implementation("org.rustls:rustls-platform-verifier:0.2.0")

    // Pinned to the newest AndroidX line that still compiles against SDK 36
    // (newer Compose/Activity/Lifecycle releases require compileSdk 37).
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    // Background subscription refresh (charging/network constrained worker).
    implementation("androidx.work:work-runtime-ktx:2.7.1")
    // Home-screen widget: Glance renders RemoteViews from composables and
    // brings no WorkManager/Compose-UI dependency of its own.
    implementation("androidx.glance:glance-appwidget:1.2.0")

    // QR generation and decoding (pure JVM, ~600 KB). Camera capture uses the
    // system camera app, so no CameraX/ML Kit stack is pulled in.
    implementation("com.google.zxing:core:3.5.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // Real org.json for local unit tests: the mockable android.jar stubs it out.
    testImplementation("org.json:json:20240303")
}
