plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.handemu.connect"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.handemu.connect"
        minSdk = 24
        targetSdk = 35
<<<<<<< HEAD
        versionCode = 240
        versionName = "0.1.240"
=======
        versionCode = 236
        versionName = "0.1.235"
>>>>>>> 9dbfb85 (build(miuix): 升到 0.9.5-rc08（图标迁 symbol 体系）)
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            // 签名密钥不入仓库：CI 用 Secret 还原后通过环境变量提供，本地放在 keystore/ 且已被 .gitignore 忽略。
            val storePath = System.getenv("DEMU_KEYSTORE_FILE")
                ?: rootProject.file("keystore/demu-release.jks").absolutePath
            val storePass = System.getenv("DEMU_KEYSTORE_PASSWORD")
            val keyPass = System.getenv("DEMU_KEY_PASSWORD") ?: storePass
            val alias = System.getenv("DEMU_KEY_ALIAS") ?: "demu"
            val store = file(storePath)
            if (store.exists() && !storePass.isNullOrBlank()) {
                storeFile = store
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            } else {
                val reason = when {
                    !store.exists() -> "缺少密钥文件 $storePath"
                    else -> "缺少 DEMU_KEYSTORE_PASSWORD"
                }
                logger.lifecycle("release 签名未配置：$reason")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/kotlin")
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    // 共享账户 UI：JitPack 独立仓库，改一处三工程跟随
    implementation("com.github.wjx2951874:demu-account-ui:v1.0.3")
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")

    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc08")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc08")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:0.9.5-rc08")
    implementation("top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc08")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc08")
    implementation("top.yukonga.miuix.kmp:miuix-squircle-android:0.9.5-rc08")
    // 仅 Android 13+ 使用；低版本通过 tools:overrideLibrary + 运行时分支隔离，不加载该类
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc08")
    implementation("androidx.navigationevent:navigationevent-compose:1.2.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 浏览器侧唯一能 P2P 的协议；只用来传数据通道，不碰摄像头/麦克风
    implementation("io.github.webrtc-sdk:android:125.6422.07")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
