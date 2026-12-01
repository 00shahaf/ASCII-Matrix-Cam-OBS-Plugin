plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.asciimatrixcam.app"
    compileSdk = 37

    defaultConfig {
        // The app's permanent ID on Google Play. (The code's own package, `namespace` above, stays com.asciimatrixcam.app.)
        applicationId = "com.asciicam.myapp"
        // Android 10+: saving to the gallery (MediaStore) needs no storage permission there.
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.0"
    }

    // Upload key for Google Play, from environment variables (never in the repo; see release.sh).
    signingConfigs {
        create("upload") {
            val ks = System.getenv("ASCIICAM_KEYSTORE_FILE")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("ASCIICAM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ASCIICAM_KEY_ALIAS")
                keyPassword = System.getenv("ASCIICAM_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Without the upload key, fall back to the debug key so the APK still installs on a phone.
            signingConfig = if (System.getenv("ASCIICAM_KEYSTORE_FILE") != null) {
                signingConfigs.getByName("upload")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
}
