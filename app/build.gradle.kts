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
        versionCode = 14
        versionName = "3.10"
    }

    // 本地与 GitHub Actions 共用同一签名，这样 CI 发布的 APK 能直接覆盖安装旧版。
    // 签名文件不进仓库：本地优先用 signing/wifidoctor.keystore，否则用 ~/.android/debug.keystore
    // （两者是同一把 debug key）；CI 构建前从 Actions Secret WD_KEYSTORE_BASE64 还原到 signing/。
    signingConfigs {
        create("shared") {
            val repoStore = rootProject.file("signing/wifidoctor.keystore")
            val debugStore = File(System.getProperty("user.home") ?: "", ".android/debug.keystore")
            storeFile = if (repoStore.exists()) repoStore else debugStore
            storePassword = System.getenv("WD_STORE_PASSWORD") ?: "android"
            keyAlias = System.getenv("WD_KEY_ALIAS") ?: "androiddebugkey"
            keyPassword = System.getenv("WD_KEY_PASSWORD") ?: "android"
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
