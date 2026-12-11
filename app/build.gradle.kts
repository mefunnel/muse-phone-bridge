import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Secrets (v0.8.1): FIRESTORE_API_KEY and COMMAND_SECRET are injected at
// build time from the environment (GitHub Actions secrets) or from
// local.properties (firestoreApiKey / commandSecret) for local builds.
// They are compiled into BuildConfig and must never appear in source —
// this repo is public, and v0.8.0 got flagged by GitHub secret scanning
// for a hardcoded key. local.properties is git-ignored.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secretValue(envName: String, propName: String): String =
    System.getenv(envName) ?: localProps.getProperty(propName, "")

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
        versionCode = 51
        versionName = "0.9.1"
        buildConfigField("String", "FIRESTORE_API_KEY", "\"${secretValue("FIRESTORE_API_KEY", "firestoreApiKey")}\"")
        buildConfigField("String", "COMMAND_SECRET", "\"${secretValue("COMMAND_SECRET", "commandSecret")}\"")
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
            versionCode = 52
            versionName = "0.9.1-tablet"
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
