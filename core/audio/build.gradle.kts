plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

// 共享 DSP 核心。
//
// 这一层是 **纯算法**：音高检测、共振峰、频谱、缓冲区、噪声门、回放状态。
// Android 与 iOS 共用同一份实现 —— 两端读数必须一致，否则「用音分指针表练声」
// 这个产品前提就没了（详见 docs/ios-port.md）。
//
// 平台胶水（采集/播放/设备路由/线程编排）**不在这里**，各端自持：
// - Android：apps/android 的 VoiceEngine（AudioRecord / AudioTrack）
// - iOS：apps/ios 的 AVAudioEngine 封装
//
// 共享的是「状态与算法」，不是「线程编排」—— 后者依赖 wait/notify、Thread.isAlive
// 这些 JVM 专有原语，在 Kotlin/Native 上没有对应物，硬搬会引入回归。
kotlin {
    androidTarget {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
                }
            }
        }
    }

    // iOS 三件套：真机（arm64）、Intel 模拟器（x64）、Apple Silicon 模拟器（arm64）。
    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            // 静态 framework：不进 App 的动态库列表，省掉 framework 本身的
            // 签名与嵌入步骤 —— CI 出 TestFlight 包时少一道手续。
            isStatic = true
            baseName = "PinkVoiceCore"
        }
    }

    // expect/actual 的「类」目前还是 Beta 状态，会刷一堆警告。
    // 所有目标统一打开，警告就干净了。
    targets.configureEach {
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // 刻意保持零依赖：核心只用 Kotlin 标准库。
            // 任何第三方库进来都会同时进 Android APK 和 iOS framework，
            // 而「主版零第三方依赖」是 README 里写明的承诺。
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    // namespace 只用于生成 R 类/BuildConfig，与 Kotlin 包名无关。
    // 保持独立，避免与 apps/android 的 R 类混淆。
    namespace = "com.vera.pinkvoice.core.audio"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 共享核心的 androidMain 里有一处 `android.util.Log` 出口（[DspLog]），
    // 单元测试跑在 JVM 上，android.jar 的方法默认是「没 mock 就抛异常」。
    // apps/android 一直开着这个开关，这里保持一致，
    // 否则任何调用到 VoiceQualityAnalyzer.process() 的用例都会炸在日志上。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// 黄金向量的生成器需要「一个开关」：平时不跑，只有显式要求时才重新生成期望值。
//
// 用 Gradle 属性（`-PregenerateGolden=true`）而不是 `-D`：
// Gradle 的 `-D` 只设到**Gradle 自己的 JVM**，测试 JVM 看不到。
tasks.withType<Test>().configureEach {
    systemProperty(
        "pinkvoice.regenerate.golden",
        providers.gradleProperty("regenerateGolden").orNull ?: "false",
    )
}
