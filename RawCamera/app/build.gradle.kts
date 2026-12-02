plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rawcam.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rawcam.app"
        minSdk = 29
        targetSdk = 35
        // Номер сборки GitHub Actions - виден в «Инфо», чтобы понимать, какая версия установлена.
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "0").toInt()
        versionCode = 1 + build
        versionName = "1.$build"
    }

    signingConfigs {
        // Постоянный debug-ключ, чтобы новые сборки ставились поверх старых без удаления.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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
