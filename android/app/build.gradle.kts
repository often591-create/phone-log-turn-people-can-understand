plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.ov"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.ov"
        minSdk = 36
        targetSdk = 37
        // 版本號：GitHub 每做一次 APK 就自動 +1（本機用 Android Studio 做的固定是 1.0）
        val runNo = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = runNo ?: 1
        versionName = if (runNo != null) "1.$runNo" else "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 只放手機用的 arm64，加上模擬器測試用的 x86_64，APK 比較小
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // 固定的簽名，這樣 GitHub 每次做出來的 APK 都能直接覆蓋安裝更新
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")   // 跟以前同一把簽名，可以直接覆蓋更新
            optimization {
                enable = false   // 開了會讓 App 一打開就閃退（測試抓到的），先關掉
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}