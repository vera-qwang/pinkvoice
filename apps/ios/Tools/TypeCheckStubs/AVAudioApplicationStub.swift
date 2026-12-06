import Foundation

/// `AVAudioApplication` 的**桩** —— 只给「本地类型检查」用，不进 App。
///
/// ## 为什么需要
///
/// `AVAudioApplication`（iOS 17 引入的麦克风权限 API）在 macOS 上
/// 被标成 unavailable —— 和 `AVAudioSession` 一个情况，
/// `-disable-availability-checking` 关不掉。
///
/// ## 边界
///
/// - 桩**不**进 Xcode 工程；
/// - 只声明类型层面的 API，方法体 `fatalError`；
/// - `tools/typecheck_ios_swift.py` 会核对它和真文件用到的 API 一致。
///
/// 真正的 iOS 构建用系统的 `AVAudioApplication`，
/// 由 CI 的 `xcodebuild build` 验证。
final class AVAudioApplication {

    private init() {}


    /// 当前 App。
    static let shared = AVAudioApplication()

    /// 麦克风权限状态。
    enum RecordPermission {
        case undetermined
        case denied
        case granted
    }

    /// 当前权限。
    var recordPermission: RecordPermission {
        fatalError("桩：只在类型检查时存在")
    }

    /// 申请麦克风权限。
    static func requestRecordPermission(completionHandler: @escaping (Bool) -> Void) {
        fatalError("桩：只在类型检查时存在")
    }
}
