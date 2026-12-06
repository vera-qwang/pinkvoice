import Foundation

/// UIKit 的最小桩 —— **只给「本地类型检查」用**，不进 App。
///
/// ## 为什么需要它
///
/// 本地只有 macOS SDK（没有 iOS SDK），而 macOS 上没有 UIKit。
/// `import UIKit` 直接就编译不过 —— 一个文件编译不过，
/// 整个模块的类型检查就都做不了。
///
/// 所以这里给一个**只声明用到的 API** 的桩：
///
/// - `UIApplication.shared.isIdleTimerDisabled`（练声时不让屏幕熄灭）
/// - `UIApplication.openSettingsURLString` + `open(_:)`（跳系统设置）
///
/// ## 边界
///
/// - 桩**不**进 Xcode 工程（`project.yml` 只包含 `PinkVoice` 目录）；
/// - 桩里的签名是我按 Apple 文档写的 —— 如果和真 API 不一致，
///   本地类型检查就查不出来。所以桩只覆盖**极小**的 API 面，
///   越少越不容易错。
///
/// 真正的 iOS 构建用的是系统 UIKit，
/// 那一步由 CI 的 `xcodebuild build` 验证。
public final class UIApplication {

    /// 当前 App。
    public static let shared = UIApplication()

    /// 屏幕是否保持常亮。
    ///
    /// 练声时要一直看着曲线，不能中途息屏。
    /// （Android 那边靠 `FLAG_KEEP_SCREEN_ON`，iOS 这边就是这个开关。）
    public var isIdleTimerDisabled: Bool = false

    /// 跳到本 App 的系统设置页。
    public static let openSettingsURLString = "app-settings:"

    /// 打开一个 URL。
    public func open(
        _ url: URL,
        options: [String: Any] = [:],
        completionHandler: ((Bool) -> Void)? = nil
    ) {
        completionHandler?(true)
    }
}
