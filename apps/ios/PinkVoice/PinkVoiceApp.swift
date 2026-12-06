import SwiftUI
import UIKit

/// App 入口。
@main
struct PinkVoiceApp: App {

    /// 模型。
    @StateObject private var model = PinkVoiceModel()

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
                .preferredColorScheme(preferredScheme)
        }
    }

    /// 按设置切深浅色（`nil` = 跟随系统）。
    private var preferredScheme: ColorScheme? {
        switch model.themeMode {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }
}

/// 根视图：处理麦克风权限的几种状态。
struct RootView: View {

    /// 模型。
    @ObservedObject var model: PinkVoiceModel

    var body: some View {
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
