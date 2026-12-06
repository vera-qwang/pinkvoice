pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PinkVoice"

// 模块布局（见 docs/ios-port.md）：
//
// - apps/android —— Android 应用（Compose UI + 平台音频胶水）
// - core/audio  —— 纯 DSP 核心，Kotlin Multiplatform，Android 与 iOS 共用一份实现
// - core/ai     —— AI 对话的「大脑」（协议/事件/提示词/状态归约），同样双端共用
//
// core/audio 与 core/ai 分开，是为了让 Android 主版（offline flavor）
// 不依赖 AI 代码 —— README 里「主版不编译 AI 代码、零第三方依赖」这条承诺要靠它兑现。
include(":apps:android")
include(":core:audio")
include(":core:ai")
