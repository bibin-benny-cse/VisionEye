plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.bibin.visioneye"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.bibin.visioneye"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        noCompress += "tflite"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)

    // Jetpack Compose
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // CameraX
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // Google Play Services Location (GPS foundation for NAVIGATION mode)
    implementation(libs.play.services.location)

    // HTTP networking for geocoding and pedestrian routing (OSRM / Nominatim)
    implementation(libs.okhttp)

    // TensorFlow Lite (On-device ML inference for YOLOv8n)
    implementation(libs.tensorflow.lite)
    // Experimental TensorFlow Lite GPU delegate (developer evaluation only; CPU remains production default)
    implementation(libs.tensorflow.lite.gpu)
    implementation(libs.tensorflow.lite.gpu.api)

    // Google ML Kit Text Recognition (On-device Latin OCR for READ mode)
    implementation(libs.mlkit.text.recognition)

    // Google ML Kit Face Detection (On-device face & head-pose detection for PEOPLE mode)
    implementation(libs.mlkit.face.detection)

    // Direct UVC acquisition for external USB webcams (arm64-v8a / armeabi-v7a / x86 / x86_64, 16KB aligned)
    implementation(libs.android.usb.camera)
    implementation(libs.android.usb.uvc)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

}