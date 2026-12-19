plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wifidoctor.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wifidoctor.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 8
        versionName = "3.4"
    }

    // 本地与 GitHub Actions 共用同一签名，这样 CI 发布的 APK 能直接覆盖安装旧版
    signingConfigs {
        create("shared") {
            storeFile = rootProject.file("signing/wifidoctor.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
        release {
            signingConfig = signingConfigs.getByName("shared")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
