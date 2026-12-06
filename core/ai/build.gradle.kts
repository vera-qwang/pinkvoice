plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

// AI 对话的「大脑」。
//
// 这里的代码是**协议与状态机**，不含传输层：
// - net/       —— 手写的 JSON 解析与 base64 编解码（百炼实时协议用）
// - realtime/  —— 事件解析（服务端 → 客户端）
// - prompt/    —— 系统提示词与音高摘要
// - chat/      —— 对话状态归约
// - settings/  —— 设置的数据模型与校验
//
// **传输层各平台自持**：Android 用 Java-WebSocket，iOS 用 URLSessionWebSocketTask。
// 协议解析、提示词、状态机是共用的 —— 那是最容易写错、也最该只有一份的部分
// （手写的 JSON 解析和 SSE 事件解析，抄一遍必然漂移）。
//
// 为什么单独一个模块、而不是并进 core/audio：
// Android 主版（offline flavor）**不依赖**本模块，
// 从而兑现 README 里「AI 的代码、权限和字符串全部在 AI 版里；主版不编译它们」
// 与「主版零第三方依赖」这两条承诺。
kotlin {
    androidTarget {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
            }
        }
    }

    // iOS 侧的 framework —— **整个 App 只链接这一个**。
    //
    // ## 为什么必须只有一个
    //
    // Kotlin/Native 的每个 framework 都自带一份 **Kotlin 运行时**。
    // 如果 App 同时链接两个（比如 PinkVoiceCore + PinkVoiceAI），
    // 运行时会被初始化两次 —— `KotlinBase.load` 里的
    // `injectToRuntime` 第二次就 panic：
    //
    //     kotlin::internal::RuntimeAssertFailedPanic
    //     +[KotlinBase load] → dyld load_images
    //
    // 表现是 **App 一启动就 SIGABRT**（还没来得及进 `main`）。
    // 这个坑踩过一次，症状很像「SwiftUI 崩了」，其实是 Kotlin 运行时。
    //
    // 正确做法（Kotlin 官方说法）：一个 App 只链接**一个** framework，
    // 其余模块通过 `export(...)` 一起打包进来。
    //
    // 所以这里 baseName 改叫 `PinkVoiceKit` —— 它装的是
    // 「core/audio + core/ai」两块的 API，不只是 AI 那部分。
    // （名字叫 PinkVoiceAI 会让人以为里面没有音频核心。）
    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            isStatic = true
            baseName = "PinkVoiceKit"
            // 把 core/audio 的 API 一起暴露出去。
            // 要求 core/audio 是 **api** 依赖（见下面的 sourceSets）。
            export(project(":core:audio"))
        }
    }

    sourceSets {
        commonMain.dependencies {
            // 依赖 core/audio：音高摘要要读音高历史，
            // 还要用同一份「男女声分界线」和数字格式化 ——
            // 这些数字两端必须一致（不然图上画的和 AI 说的会打架）。
            // **api** 不是 implementation —— 因为 framework 要 `export` 它。
            // 用 implementation 的话 `export()` 会报
            // 「依赖未指定为 API-dependencies」。
            api(project(":core:audio"))

            // 刻意保持零第三方依赖：只用 Kotlin 标准库。
            // WebSocket 客户端属于传输层，各平台自持。
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }

    targets.configureEach {
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
            }
        }
    }
}

android {
    namespace = "com.vera.pinkvoice.core.ai"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
