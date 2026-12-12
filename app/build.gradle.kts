plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.silbato.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.silbato.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // A fixed signing key lets each new build install over the previous one.
    // The keystore comes from the build environment (a GitHub secret in CI) and is never committed.
    // Without it, the build falls back to Android's random debug key.
    val ksPath = System.getenv("SILBATO_KEYSTORE")
    val ksPass = System.getenv("SILBATO_KEYSTORE_PASSWORD")
    val fixedKey = !ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() && file(ksPath).exists()
    if (fixedKey) {
        signingConfigs {
            create("fixed") {
                storeFile = file(ksPath!!)
                storePassword = ksPass
                keyAlias = "silbato"
                keyPassword = ksPass
            }
        }
        buildTypes.getByName("debug").signingConfig = signingConfigs.getByName("fixed")
    }

    buildTypes {
        // Debuggable apps run Java/Kotlin code several times slower on Android; the pixel loops that feed the
        // models are heavy, so the test APK is built as non-debuggable.
        getByName("debug") { isDebuggable = false }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
    }
    androidResources { noCompress += "onnx" }
}

dependencies {
    implementation(project(":core"))
    // No Google Play Services anywhere: runs on GrapheneOS, LineageOS, and F-Droid builds.
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    // Open-source on-device inference for the plate detector and plate OCR models.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
