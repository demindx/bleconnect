/*
Pattern: Minimum SDK floor (minSdk 29)
Where: android/app/app/build.gradle.kts (this file), defaultConfig.minSdk
Why: Android 10 (API 29) is the floor because the legacy Downloads path for
     Android 9 and below is dropped: file storage uses MediaStore Downloads
     with RELATIVE_PATH/IS_PENDING, which only exist on API 29+. The
     specification explicitly allows dropping the Android 9 and below branch
     (docs/spec.md 12.2 "Storage"), so supporting it would add a second,
     permission-heavy storage code path for devices below the floor.
Rejected alternative: minSdk 26 with a legacy external-storage path and
     WRITE_EXTERNAL_STORAGE; it adds an untested branch, a runtime storage
     permission, and scoped-storage edge cases for no supported device the
     project targets.
*/

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.bleconnect.app"
    compileSdk = 34
    // AGP 8.11 selects its default build tools (35.0.0) automatically.

    defaultConfig {
        applicationId = "org.bleconnect.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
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

    buildFeatures {
        compose = true
    }

    sourceSets.getByName("test").resources.srcDir(
        // Shared golden wire vectors at <repo>/protocol/vectors. Gradle resolves
        // relative srcDir paths against this module directory (android/app/app),
        // while the literal "../../protocol/vectors" is written relative to the
        // Gradle root (android/app/), so anchor it at rootDir explicitly.
        rootDir.resolve("../../protocol/vectors")
    )
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Wire-protocol JSON. See the pattern note in
    // app/src/main/java/org/bleconnect/app/protocol/Json.kt for why Gson is
    // used instead of org.json or kotlinx.serialization.
    implementation("com.google.code.gson:gson:2.11.0")

    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
