plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bydhud.bridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bydhud.bridge"
        // DiLink 7.0UI / 2606 实测为 Android 12 (API 32)，个别分支 11/14，故 minSdk 28 覆盖更广
        minSdk = 28
        targetSdk = 32
        versionCode = 27
        versionName = "1.9.0"

        // 车机为 arm64-v8a 且无 GMS；同时输出 arm64 与通用包，方便手机测试
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            // 正式包开 R8：debug 包不受影响。守护进程入口靠 proguard-rules.pro 的 bsp.** 保留。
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
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
