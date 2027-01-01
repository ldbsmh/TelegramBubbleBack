plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.ldbsmh.telegrambubbleback"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.ldbsmh.telegrambubbleback"
        // 预测性返回回调需 API 33+（动画回调 34+，运行时分流）
        minSdk = 33
        targetSdk = 37
        versionCode = 6
        versionName = "0.1.5"
    }

    buildTypes {
        debug {
            // 默认 debug keystore 签名，可直接安装验证；非正式签名。
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 未配置签名凭据：release 产物为未签名 APK，不能直接安装。
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = false
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            merges += "META-INF/xposed/*"
            excludes += "**"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
}
