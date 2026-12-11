plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.muse.phonebridge"
    compileSdk = 34

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.muse.phonebridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 37
        versionName = "0.6.10"
    }

    // Two builds from one codebase: phone (default) and tablet.
    // The tablet build has its own app id + name so it installs as a
    // separate app, and it keeps the screen on while the server runs.
    flavorDimensions += "device"
    productFlavors {
        create("phone") {
            dimension = "device"
            manifestPlaceholders["appLabel"] = "MusePhoneBridge"
        }
        create("tablet") {
            dimension = "device"
            applicationIdSuffix = ".tablet"
            versionCode = 38
            versionName = "0.7.0-tablet"
            manifestPlaceholders["appLabel"] = "MuseTabletBridge"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
