import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "site.smartcaptcha.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "site.smartcaptcha.app"
        minSdk = 24
        targetSdk = 34
        versionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 101
        versionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.0.7"

        // 1) Start.io App ID (Works directly on website/sideloaded APK without any store)
        resValue("string", "startio_app_id", "211545358")

        // 2) Unity Ads Game ID (Highest eCPM Rewarded Video — works with FREE Amazon / Samsung / Indus Appstore listing!)
        resValue("string", "unity_game_id", "000000000")
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_PATH") ?: "release.jks"
            val ksFile = file(ksPath)
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "SmartCaptcha2026!"
                keyAlias = System.getenv("KEY_ALIAS") ?: "smartcaptcha"
                keyPassword = System.getenv("KEY_PASSWORD") ?: "SmartCaptcha2026!"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (file(System.getenv("KEYSTORE_PATH") ?: "release.jks").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.browser:browser:1.8.0")
    // Start.io (StartApp) In-App SDK 5.5.2 — works on website/sideloaded APKs WITHOUT Play Store
    implementation("com.startapp:inapp-sdk:5.5.2")
    // Unity Ads SDK 4.14.2 — Tier-1 Rewarded Video eCPM (pair with free Amazon/Samsung/Indus Appstore URL)
    implementation("com.unity3d.ads:unity-ads:4.14.2")
    implementation("com.google.android.gms:play-services-ads-identifier:18.1.0")
}
