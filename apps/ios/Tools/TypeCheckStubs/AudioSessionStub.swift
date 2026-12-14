import Foundation

/// `AudioSession` 的**桩** —— 只给「本地类型检查」用，不进 App。
///
/// ## 为什么需要
///
/// `AVAudioSession`（以及 `AVAudioApplication`）在 **macOS 上被标成 unavailable**
/// —— 它们是 iOS 专有的。`swiftc` 的
/// `-disable-availability-checking` 只能关掉「版本可用性」检查，
/// 关不掉这种**显式**的 unavailable。
///
/// 所以本地类型检查时，macOS SDK 里那个 `AVAudioSession` 用不了。
///
/// ## 边界
///
/// - 桩**不**进 Xcode 工程（`project.yml` 只包含 `PinkVoice` 目录）；
/// - 桩只声明**类型层面**的 API（签名与常量），
///   方法体一律 `fatalError` —— 本地检查不会真的跑它们；
/// - `tools/typecheck_ios_swift.py` 会**核对桩和真文件的公开 API 是否一致**
///   （名字集合比对），不一致就报错 —— 防止桩悄悄过期。
///
/// 真正的 iOS 构建用的是系统的 `AVAudioSession`，
/// 那一步由 CI 的 `xcodebuild build` 验证。
enum AudioSession {

    /// 采集 + 播放用的采样率。
    static let sampleRate: Double = 48000

    /// 分析用的采样率（16 kHz）。
    static let analysisRate: Int = 16000

    /// 配置会话（桩：只声明签名）。
    static func configure(allowBluetooth: Bool) throws {
        fatalError("桩：只在类型检查时存在")
    }

    /// 停掉会话（桩：只声明签名）。
    static func deactivate() {
        fatalError("桩：只在类型检查时存在")
    }

    /// 回放专用：切成媒体播放通道（桩：只声明签名）。
    static func configureForPlayback() {
        fatalError("桩：只在类型检查时存在")
    }

    /// 现在是不是 `.voiceChat` 模式（桩：只声明签名）。
    static var isVoiceChatMode: Bool {
        fatalError("桩：只在类型检查时存在")
    }

    /// 采集 + 播放的固有延迟（毫秒）—— 估计值。
    static var estimatedLatencyMs: Double {
        fatalError("桩：只在类型检查时存在")
    }

    /// 当前的输出设备（桩：只声明签名）。
    static func currentOutput() -> OutputDevice {
        fatalError("桩：只在类型检查时存在")
    }

    /// 当前的音频路由（人类可读，桩：只声明签名）。
    static func describeRoute() -> String {
        fatalError("桩：只在类型检查时存在")
    }

    /// 输出设备（类型 + 名字）。
    struct OutputDevice: Equatable {

        /// 设备类型。
        enum Kind: Equatable {
            case bluetooth
            case wired
            case speaker
            case other
        }

        /// 类型。
        let kind: Kind

        /// 显示用的名字。
        let name: String

        /// 能不能返听。
        var canMonitor: Bool {
            switch kind {
            case .bluetooth, .wired:
                return true
            case .speaker, .other:
                return false
            }
        }
    }
}
