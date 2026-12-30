plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.samglass.xposed"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.samglass.xposed"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1-proto"
    }

    signingConfigs {
        // Fixed keystore checked into the repo (throwaway, prototype-only key)
        // so every CI build is signed the same way. Without this, GitHub
        // Actions generates a fresh debug keystore on every run, and Android
        // refuses to install a differently-signed build over the last one.
        create("samglass") {
            storeFile = file("samglass-debug.keystore")
            storePassword = "samglass123"
            keyAlias = "samglass"
            keyPassword = "samglass123"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("samglass")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("samglass")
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
    // Classic Xposed API. LSPosed implements this API for compatibility,
    // so modules built against it load fine under LSPosed.
    compileOnly("de.robv.android.xposed:api:82")
    implementation("androidx.annotation:annotation:1.9.1")
}

