import SwiftUI

/// 设置面板。
///
/// ## 与 Android 版的对应
///
/// | Android | iOS |
/// |---|---|
/// | 外观（跟随系统/浅色/深色） | ✓ |
/// | 降噪滑块 | ✓ |
/// | 人声增强滑块 | ✓ |
/// | 回放窗口（10/20/30 秒） | ✓ |
/// | 高级（视觉对齐 + 诊断值） | 已删（见下） |
/// | AI 对话设置 | Phase 5 |
///
/// ## 为什么没有「高级」区
///
/// Android 的「高级」区里是诊断值（延迟明细、返听丢样、当前输出设备）。
/// iOS 这边**删掉了**，因为那几行给不出「看完能做什么」的信息：
///
/// - iOS 拿不到实测延迟 —— `inputLatency` / `outputLatency` 是系统**报的**估计值，
///   蓝牙链路上尤其不准（见 `docs/ios-port.md` §9.3）；
/// - 系统报的延迟在 iOS 上经常是 0，读出来只会让人更困惑。
///
/// 对齐量本身还在**主界面底部**（`VoiceScreen` 的「对齐 ≈ X ms」）——
/// 带「≈」，标明它是估计值，不是 Android 那种实测数字。
///
/// ## 隐私承诺为什么不在这个面板里
///
/// Android 的面板底部有一条脚注（「麦克风音频只在设备内存中流转，不落盘、不上传。」），
/// iOS 这边**不放**：
///
/// - iOS 的隐私边界靠的是**代码层面**的保证 —— 二进制里根本没有网络框架依赖
///   （删掉 AI 对话之后），而不是系统级开关
///   （见 `docs/ios-port.md` §10）；
/// - 「iOS 没有系统级禁止联网」这种解释，对用户没有信息量，反而像在辩解；
/// - 承诺放在 App Store 隐私标签和仓库的 `docs/privacy.md` 里就够了。
struct SettingsSheet: View {

    /// 模型。
    @ObservedObject var model: PinkVoiceModel

    /// 当前配色方案（**从自己的环境取**）。
    ///
    /// ## 为什么不能从外面传进来
    ///
    /// sheet 在弹出的时候会把环境「拍个快照」——
    /// 之后 `preferredColorScheme` 再变，它也不跟着变。
    /// 于是会出现「主界面已经变深色，设置面板还是浅色」。
    ///
    /// 修法是给面板**自己**也套一次 `preferredColorScheme`（见 `body`），
    /// 而且那个值**永远是具体的深/浅**（见 `PinkVoiceModel.sheetScheme`）——
    /// 撤掉覆盖（`nil`）不会让面板重新读一次环境，
    /// 那样「深色 → 跟随系统」时它会卡在深色。
    @Environment(\.colorScheme) private var colorScheme

    /// 关闭。
    @Environment(\.dismiss) private var dismiss

    /// 色板（按当前配色方案取）。
    private var palette: VoicePalette { VoicePalette.of(colorScheme) }

    var body: some View {
        // `NavigationStack` 是 iOS 16+；macOS 12 只有老的 `NavigationView`。
        //
        // 分成两个分支是为了让**本地类型检查**能跑通（用的是 macOS SDK）——
        // 而 `#if` 的假分支不做类型检查，所以 iOS 那边
        // 由 CI 的 xcodebuild build 照常验。
        //
        // `preferredColorScheme` **必须写在每个分支里面**：
        // 两个分支的类型不同（NavigationStack / NavigationView），
        // 合起来没有共同的上下文类型，修饰符会解析不出来。
        //
        // **面板自己也要套主题** ——
        // sheet 不会跟着外面的 `preferredColorScheme` 变（见上面 `colorScheme` 的说明）。
        #if os(iOS)
        NavigationStack {
            formContent
        }
        .preferredColorScheme(model.sheetScheme)
        #else
        NavigationView {
            formContent
        }
        .preferredColorScheme(model.sheetScheme)
        #endif
    }

    /// 表单本体（两种导航容器里都一样）。
    private var formContent: some View {
        Form {
                // ---- 外观 ----
                Section("外观") {
                    Picker("主题", selection: $model.themeMode) {
                        ForEach(ThemeMode.allCases, id: \.self) { mode in
                            Text(mode.displayName).tag(mode)
                        }
                    }
                    .pickerStyle(.segmented)
                }

                // ---- 返听 ----
                Section("返听") {
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("降噪")
                            Spacer()
                            Text("\(Int(model.noiseReductionLevel * 100))%")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(
                            value: $model.noiseReductionLevel,
                            in: 0...1
                        )
                        Text("降噪只影响耳朵里听到的声音，曲线和读数仍是真实声音。")
                            .font(.system(size: 11))
                            .foregroundStyle(palette.axisLabel)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("人声增强")
                            Spacer()
                            Text("\(Int(model.voiceEnhanceLevel * 100))%")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(
                            value: $model.voiceEnhanceLevel,
                            in: 0...1
                        )
                        Text("把人声自动提到舒服的音量，再补一点清晰度。同样只影响耳朵，曲线和读数不变。")
                            .font(.system(size: 11))
                            .foregroundStyle(palette.axisLabel)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("音量")
                            Spacer()
                            Text("\(Int(model.monitorVolume * 100))%")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(
                            value: $model.monitorVolume,
                            in: 0...1
                        )
                    }
                }

                // ---- 频率范围 ----
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("下限")
                            Spacer()
                            Text("\(Int(model.rangeMin)) Hz")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(value: $model.rangeMin, in: 40...400, step: 10)
                    }
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("上限")
                            Spacer()
                            Text("\(Int(model.rangeMax)) Hz")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(value: $model.rangeMax, in: 100...1000, step: 10)
                    }
                } header: {
                    Text("频率范围")
                } footer: {
                    Text("也可以直接在曲线上上下拖动来平移。范围是 \(Int(model.rangeMin))–\(Int(model.rangeMax)) Hz。")
                        .font(.system(size: 11))
                }

                // ---- 回放 ----
                Section("回放") {
                    Picker("窗口", selection: $model.windowSeconds) {
                        ForEach([10, 20, 30], id: \.self) { seconds in
                            Text("\(seconds) 秒").tag(seconds)
                        }
                    }
                    .pickerStyle(.segmented)
                    Text("只回放最近这一段，音频只在内存里，不落盘不上传。")
                        .font(.system(size: 11))
                        .foregroundStyle(palette.axisLabel)
                }
            }
            .navigationTitle("设置")
            // `navigationBarTitleDisplayMode` 是 iOS 专有的（macOS 没有）。
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
    }
}
