plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.vera.pinkvoice"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "com.vera.pinkvoice"
        minSdk = 26
        targetSdk = 36
        // 版本号可以由 CI 用 -PversionCode= / -PversionName= 覆盖
        versionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull() ?: 1
        versionName = providers.gradleProperty("versionName").orNull ?: "1.0.0-beta1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 两个版本，共用同一套代码：
    //
    // - offline：现在这个「没有 INTERNET 权限」的版本。
    // - ai：独立包名、单独安装，额外带语音 AI 对话；它需要 INTERNET。
    //
    // 两边的 minSdk 一样（26）：早期版本曾经把 ai 提到 33，因为要把
    // 采集流注入系统语音识别器（EXTRA_AUDIO_SOURCE）。现在语音识别改成
    // 第三方多模态模型、不再依赖系统识别器，这个限制自然没有了。
    //
    // AI 的代码、权限和字符串全部在 src/ai/ 里；主版不编译它们。
    flavorDimensions += "edition"

    productFlavors {
        create("offline") {
            dimension = "edition"
            applicationId = "com.vera.pinkvoice"
        }
        create("ai") {
            dimension = "edition"
            applicationId = "com.vera.pinkvoice.ai"
        }
    }

    signingConfigs {
        // 工程内自带 debug keystore，避免依赖 ~/.android（沙箱/CI 环境常不可写）
        create("localDebug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }

        // 发布签名。
        //
        // CI 通过环境变量注入正式密钥：
        //   PINKVOICE_KEYSTORE_PATH      keystore 文件路径
        //   PINKVOICE_KEYSTORE_PASSWORD  密钥库口令
        //   PINKVOICE_KEY_ALIAS          密钥别名
        //   PINKVOICE_KEY_PASSWORD       密钥口令
        //
        // 没配这些变量时退回工程内的 debug keystore——这样 Release workflow
        // 不会因为"没配密钥"直接失败，用户也总能下到一个能装的 APK。
        // （用正式密钥时记得把 release.keystore 加进 .gitignore）
        create("release") {
            val path = providers.environmentVariable("PINKVOICE_KEYSTORE_PATH").orNull
            if (path != null) {
                // 明确指定了密钥路径却找不到文件 —— **直接失败**。
                // 之前这里是静默退回 debug keystore，结果发布出去的
                // "正式版"其实是 debug 签名的，用户装了正式签名版会装不上。
                // 宁可构建失败，也不要悄悄发一个签名不对的包。
                val f = file(path)
                require(f.exists()) {
                    "PINKVOICE_KEYSTORE_PATH 指向的文件不存在: $path"
                }
                storeFile = f
                storePassword = providers.environmentVariable("PINKVOICE_KEYSTORE_PASSWORD").orNull ?: "android"
                keyAlias = providers.environmentVariable("PINKVOICE_KEY_ALIAS").orNull ?: "androiddebugkey"
                keyPassword = providers.environmentVariable("PINKVOICE_KEY_PASSWORD").orNull ?: "android"
                println("[签名] 使用正式密钥: $path (alias=$keyAlias)")
            } else {
                storeFile = rootProject.file("debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                println("[签名] 未配置 PINKVOICE_KEYSTORE_PATH，退回仓库内的 debug keystore")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("localDebug")
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            // 先不开 R8：Compose + R8 的规则容易踩坑，
            // 而 Release APK 的体积本来就不敏感。
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // MainActivity 用 BuildConfig.APPLICATION_ID 拼诊断广播的 action
        // （主版/AI 版两个包并存时不会互相触发）。
        buildConfig = true
    }

    // debug 版给一个比任何 release 都大的 versionCode。
    //
    // release 用的是 yyMMddHH（`date +%y%m%d%H`），最大能到 99123123；
    // 这里从 1 亿起，保证永远比 release 新。
    //
    // 不设的话，装过 release 版之后再装 debug 会被系统拒掉：
    //   INSTALL_FAILED_VERSION_DOWNGRADE: version code 1 is older
    //   than current 26111514
    // 只能先卸载重装，而卸载会丢 App 数据——调试时很烦，
    // 而且会让人误以为"改了代码但没生效"（其实装的是旧的 release）。
    androidComponents {
        onVariants { variant ->
            if (variant.buildType == "debug") {
                variant.outputs.forEach { output ->
                    output.versionCode.set(100_000_000)
                }
            }
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // 共享 DSP 核心（Kotlin Multiplatform）。Android 与 iOS 用的是**同一份实现** ——
    // 两端读数必须一致，否则「用音分指针表练声」这个产品前提就没了。
    //
    // 用 api 而不是 implementation：Android 侧的 VoiceEngine / UI 会把 core 的类型
    // 暴露在公开 API 上（比如 LatencyInfo、ReplayAction），implementation 会让这些
    // 类型在编译期变成「不可见的实现细节」。
    api(project(":core:audio"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)

    // AI 版专属依赖：WebSocket 客户端（连百炼实时语音端点）。
    //
    // 用 flavor 级依赖（aiImplementation）而不是 implementation ——
    // 主版 APK 里不会打进这个库，「零第三方依赖」的卖点不受影响。
    //
    // 为什么需要它：Android 没有向应用层开放 WebSocket API
    // （java.net.http.WebSocket 在 android.jar 里不存在），
    // 而百炼的实时语音只有 WebSocket 入口。
    // Java-WebSocket 是阿里云自家 Android Demo 用的同一个库（Apache-2.0，纯 Java）。
    add("aiImplementation", libs.java.websocket)
    // 它的日志走 slf4j，没有实现时会在 logcat 刷一行警告；用 nop 实现让它闭嘴。
    add("aiImplementation", libs.slf4j.nop)

    // AI 共享核心（协议解析、提示词、状态机）——
    // **只有 AI 版依赖**，主版（offline flavor）不编译它。
    //
    // 这就是「AI 的代码全部在 AI 版里；主版不编译它们」这条承诺的实现：
    // 主版连 core/ai 这个模块都不会打包进去。
    add("aiImplementation", project(":core:ai"))
}
