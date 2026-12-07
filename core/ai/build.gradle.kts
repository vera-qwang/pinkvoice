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

    // iOS **没有**目标 —— 这个模块不进 iOS 版。
    //
    // ## 为什么
    //
    // iOS 版不做 AI 对话（2026-12），所以 iOS 侧一行 AI 代码都不该有：
    // 二进制里没有网络层、没有密钥存储、隐私申报可以写「不收集数据」。
    //
    // 于是 iOS 的 framework 由 `core/audio` 直接产出（`PinkVoiceCore`），
    // 本模块只服务 Android 的 AI flavor。
    //
    // ## 如果哪天 iOS 要把 AI 加回来
    //
    // **不要**给本模块加一个独立的 framework 然后和 `PinkVoiceCore` 一起链接 ——
    // Kotlin/Native 的每个 framework 都自带一份 Kotlin 运行时，
    // 两个一起链接会让运行时初始化两次：
    //
    //     kotlin::internal::RuntimeAssertFailedPanic
    //     +[KotlinBase load] → dyld load_images → SIGABRT
    //
    // 表现是 App 一启动就闪退（还没进 main）。这个坑踩过一次，
    // 详见 docs/ios-port.md §B。
    //
    // 正确做法：一个 App 只链接一个 framework，把本模块 `export` 进去 ——
    // 就像这次删掉之前那样（framework 由本模块产出、export core/audio）。

    sourceSets {
        commonMain.dependencies {
            // 依赖 core/audio：音高摘要要读音高历史，
            // 还要用同一份「男女声分界线」和数字格式化 ——
            // 这些数字两端必须一致（不然图上画的和 AI 说的会打架）。
            implementation(project(":core:audio"))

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
