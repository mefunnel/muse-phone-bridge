plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.muse.phonebridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.muse.phonebridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 33
        versionName = "0.6.6"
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
    // Wake-word engine for the voice assistant ("Jarvis").
    // Vosk: open source, on-device, no account/key.
    implementation("com.alphacephei:vosk-android:0.3.75")
}
