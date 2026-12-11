import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Release signing comes from CI secrets (see .github/workflows/build.yml).
val keystorePath: String? = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.alph7.autotyper"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.alph7.autotyper"
        minSdk = 28 // BluetoothHidDevice, the Bluetooth keyboard role, starts at API 28
        targetSdk = 36 // 37 would need the ACCESS_LOCAL_NETWORK runtime permission
        versionCode = 5
        versionName = "3.1.0"
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    // Two builds from one codebase, differing only in how they update:
    // "github" downloads and installs its own APK from GitHub releases; "play" uses Play in-app updates.
    flavorDimensions += "store"
    productFlavors {
        create("github") { dimension = "store" }
        create("play") { dimension = "store" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true // VERSION_NAME for the update check
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.zxing.android.embedded)
    implementation(libs.okhttp) // the encrypted WebSocket to the PC, and GitHub update downloads
    "playImplementation"(libs.play.app.update.ktx)
    // app-update pulls in an old Fragment; registerForActivityResult needs 1.3.0+ (lint InvalidFragmentVersionForActivityResult).
    "playImplementation"(libs.androidx.fragment)

    testImplementation(libs.junit)
    testImplementation(libs.json) // the real org.json; Android's copy is stubbed in unit tests
}
