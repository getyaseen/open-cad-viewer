plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release key: decrypted by the workflow only when the ANDROID_KEY_PASSPHRASE secret is set.
val releaseKey = file("upload.jks")

android {
    namespace = "com.juraijlabs.opencadviewer"
    compileSdk = 34
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.juraijlabs.opencadviewer"
        minSdk = 26
        targetSdk = 34
        // Every workflow run gets a higher version code, so Play accepts each upload.
        versionCode = (System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0) + 10
        versionName = "1.5.4"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (releaseKey.exists()) {
            create("release") {
                storeFile = releaseKey
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "opencadviewer"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseKey.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }

    // The drawing engine lives in /core and is shared with the iPhone app.
    sourceSets {
        getByName("main") {
            java.srcDir("../core")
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
    implementation("com.google.android.material:material:1.12.0")
}
