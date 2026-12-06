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

    // iOS 侧的 framework。
    //
    // baseName 与 core/audio 的不同（PinkVoiceAI vs PinkVoiceCore），
    // 两个 framework 会被一起链接进 App。
    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            isStatic = true
            baseName = "PinkVoiceAI"
        }
    }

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
