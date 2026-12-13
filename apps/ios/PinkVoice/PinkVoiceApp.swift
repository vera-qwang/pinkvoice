import SwiftUI
import UIKit

/// App 入口。
@main
struct PinkVoiceApp: App {

    /// 模型。
    @StateObject private var model = PinkVoiceModel()

    var body: some Scene {
        WindowGroup {
            // **顺序很重要**：观察器必须在 `preferredColorScheme` 的**外面**，
            // 这样它读到的才是系统的配色（见 `SystemSchemeWatcher` 的说明）。
            SystemSchemeWatcher(model: model) {
                RootView(model: model)
                    .preferredColorScheme(model.rootScheme)
            }
        }
    }
}

/// 把**系统配色变化**这件事报给模型。
///
/// ## 它是干什么的
///
/// 系统外观变了（用户改了系统设置、或者日落自动变深色），
/// App 得跟着变 —— 靠的是 SwiftUI 环境里的 `colorScheme` 变化通知。
///
/// 这里的视图读了那个环境值，所以系统一变它就重画，
/// 连带把变化报给模型（模型再通知设置面板）。
///
/// ## 为什么它必须在 `preferredColorScheme` 的外面
///
/// `preferredColorScheme` 会**覆盖**子树的配色方案，
/// 而且这个覆盖会**污染整个 App 的环境**（实测：强制深色时，
/// App 里连「系统是什么」都读不出来了 —— 见
/// `PinkVoiceModel.currentSystemScheme` 的说明）。
///
/// 所以「跟随系统」时主界面**不施加覆盖**（`rootScheme` 返回 `nil`），
/// 这样系统一变，这个观察器就收到通知。
struct SystemSchemeWatcher<Content: View>: View {

    /// 模型（用来把系统配色变化报进去）。
    @ObservedObject var model: PinkVoiceModel

    /// 要包裹的内容（App 主体）。
    @ViewBuilder var content: () -> Content

    /// 当前配色方案。
    ///
    /// 读了它，系统一变这个视图就重画。
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        content()
            .onAppear { model.updateSystemScheme(scheme) }
            // iOS 17 起的写法：**两个参数**的 action。
            //
            // 老写法 `onChange(of:perform:)`（一个参数）从 iOS 17 起废弃了，
            // 新参数版本能同时拿到「旧值」和「新值」，
            // 而且不需要在闭包里和 `@State` 的旧值做比较。
            //
            // （`RootView` 里的 `scenePhase` 那处早就是新写法了。）
            .onChange(of: scheme) { _, newScheme in
                model.updateSystemScheme(newScheme)
            }
    }
}

/// 根视图：处理麦克风权限的几种状态。
struct RootView: View {

    /// 模型。
    @ObservedObject var model: PinkVoiceModel

    /// App 是不是在前台。
    ///
    /// ## 为什么需要它
    ///
    /// 麦克风权限**只在 init 里查过一次**。用户被拒 → 点「去系统设置」→
    /// 打开权限 → 回到 App：`micPermission` 还是 `.denied`，
    /// 于是永远停在这一页，只能杀进程重开。
    ///
    /// Android 那边一直有处理（`Lifecycle.Event.ON_RESUME` 重新判定），
    /// iOS 之前没有 —— 这是个死路。
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        content
            .onChange(of: scenePhase) { _, phase in
                // 回前台：重新查权限（用户在设置里改过）、
                // 并且如果这时候在「监听中」但权限已经没了，收掉引擎。
                guard phase == .active else { return }
                model.refreshPermission()
                if model.micPermission != .granted, model.state.isRunning {
                    model.stop()
                }
            }
    }

    @ViewBuilder
    private var content: some View {
        switch model.micPermission {
        case .unknown:
            PermissionGate(
                title: "需要麦克风权限",
                message: "这个 App 用麦克风实时分析你唱歌时的音高，并在耳机里同步返听。\n\n音频只在本机内存里流转，不落盘、不上传。",
                buttonTitle: "允许使用麦克风",
                action: { model.requestPermission() }
            )
        case .denied:
            PermissionGate(
                title: "麦克风权限被拒绝了",
                message: "没有麦克风就没法分析音高。\n\n可以到「设置 → PinkVoice → 麦克风」里重新打开。",
                buttonTitle: "去系统设置",
                action: {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                }
            )
        case .granted:
            VoiceScreen(model: model)
        }
    }
}

/// 权限引导页。
struct PermissionGate: View {

    /// 标题。
    let title: String

    /// 说明。
    let message: String

    /// 按钮文字。
    let buttonTitle: String

    /// 动作。
    let action: () -> Void

    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        let palette = VoicePalette.of(colorScheme)
        VStack(spacing: 20) {
            Image(systemName: "mic.fill")
                .font(.system(size: 52))
                .foregroundStyle(palette.brandBlue)

            Text(title)
                .font(.system(size: 22, weight: .bold))
                .foregroundStyle(palette.primaryText)

            Text(message)
                .font(.system(size: 15))
                .foregroundStyle(palette.axisLabel)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)

            Button(action: action) {
                Text(buttonTitle)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(palette.inkOnBrand)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .fill(palette.brandBlue)
                    )
            }
        }
        .padding(28)
    }
}
