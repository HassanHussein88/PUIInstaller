import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
    id("com.android.application")
}

kotlin {
    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.animation)
        }
        androidMain.dependencies {
            implementation("androidx.activity:activity-compose:1.9.3")
            implementation("androidx.core:core-ktx:1.13.1")
            implementation("androidx.core:core-splashscreen:1.0.1")
            // 核心破解：Xposed 模块能力（api 只在编译期用，运行时由 LSPosed 注入）
            compileOnly("io.github.libxposed:api:101.0.0")
            implementation("io.github.libxposed:service:101.0.0")
            implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
            // 未签名包重签：APK v2/v3 签名直接用 Google 的 apksig（AGP 内部同款，离线可用）
            implementation("com.android.tools.build:apksig:8.1.2")
            // 说明：上游这里还有一条 gsai.sdk:sharedview-kit（金标联盟「一镜到底」）。
            // 它只存在于 ITGSA 的内网 Maven（http://nexus.itgsa.com:5566），
            // GitHub Actions 的构建机拉不到，AAR 本身也不允许再分发，
            // 所以本 fork 去掉了这条依赖；ui/anim/SeamlessNav.kt 里换成了普通跳转。
        }
    }
}

android {
    namespace = "com.panl.installer"
    compileSdk = 37

    // CI 上生成的签名证书（GitHub Actions 的 build.yml 会写这几个环境变量）。
    // 没有就用 debug 签名，本地构建照旧能跑。
    signingConfigs {
        val ciKeystore = System.getenv("PUI_KEYSTORE")
        if (ciKeystore != null) {
            create("ci") {
                storeFile = file(ciKeystore)
                storePassword = System.getenv("PUI_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PUI_KEY_ALIAS") ?: "pui"
                keyPassword = System.getenv("PUI_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        // 三个包名，同一份代码：
        //
        //   aosp（默认）   com.android.packageinstaller        AOSP / 大多数 ROM 的系统安装器
        //   google         com.google.android.packageinstaller Pixel / ColorOS 等带「Google 安装器」的 ROM
        //   standalone     com.panl.pui                         普通应用包名，和系统安装器共存
        //
        // 前两个是「模块接管系统安装器」用的（包名必须和系统那份一致）；
        // standalone 是本 fork 的默认交付形态：靠 root `pm install` 装东西，
        // 不占系统安装器的包名，所以能和出厂安装器、以及已经装着的 PUI 同时存在，
        // 也不会再出现「系统确认意图指回自己」的死循环。
        applicationId = when (providers.gradleProperty("puiVariant").getOrElse("aosp").lowercase()) {
            "google" -> "com.google.android.packageinstaller"
            "standalone" -> "com.panl.pui"
            else -> "com.android.packageinstaller"
        }
        minSdk = 34
        targetSdk = 37
        // 高于系统自带（ColorOS 17 的 Google 安装器是 37，AOSP 17.7.4 是 17700004），
        // 模块覆盖 / 覆盖安装时才能生效。
        // 版本规则：从 3.7.0 起，**每次改动 versionName 只加 patch（3.7.0 → 3.7.1 → …）**；
        // versionCode 每次迭代 **+10**（3.7.72 起：109000001 → 109000011 → …；更早是 +1000000），
        // 且必须 ≥ 系统预装的版本，否则 PMS 会拒绝覆盖安装
        // （System app cannot be downgraded to older than its preloaded version）。
        versionCode = 109001191
        versionName = "3.8.91"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        getByName("release") {
            // R8 tree-shaking：dex 占了 APK 的 90%+，只保留真正用到的库代码。
            // 规则见 proguard-rules.pro —— 关键是不混淆、不优化，只做裁剪。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // CI 里有 PUI_KEYSTORE 就用它，没有就退回 debug 签名
            signingConfig = if (System.getenv("PUI_KEYSTORE") != null) {
                signingConfigs.getByName("ci")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}
