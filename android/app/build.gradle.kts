plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// new-signing-key.sh makes these once. Android installs an update only over an app signed with the same key.
val keystore = rootProject.file("signing/rephoto.p12")
val keypass = rootProject.file("signing/password.txt")

android {
    namespace = "local.rephoto"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "local.rephoto"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("release") {
            if (keystore.isFile && keypass.isFile) {
                storeFile = keystore
                storeType = "PKCS12"
                storePassword = keypass.readText().trim()
                keyAlias = "rephoto"
                keyPassword = keypass.readText().trim()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("androidx.camera:camera-camera2:1.6.2")
    implementation("androidx.camera:camera-lifecycle:1.6.2")
    implementation("androidx.camera:camera-compose:1.6.2")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("org.maplibre.gl:android-sdk:13.7.1")
    // MapLibre's own HTTP client, named here only to give it the User-Agent OpenStreetMap asks for.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // The last 4.x: 5.0 moved SIFT and findHomography out of these packages.
    implementation("org.opencv:opencv:4.14.0")

    testImplementation("junit:junit:4.13.2")
}
