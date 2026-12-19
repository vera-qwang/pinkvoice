import SwiftUI

/// 设置面板。
///
/// ## 与 Android 版的对应
///
/// | Android | iOS |
/// |---|---|
/// | 外观（跟随系统/浅色/深色） | ✓ |
/// | 返听音量滑块 | ✓ |
/// | 频率范围（两个滑块，互斥） | ✓ |
/// | 回放窗口（10/20/30 秒） | ✓ |
/// | 降噪滑块 | ✗（见下） |
/// | 人声增强滑块 | ✗（见下） |
/// | 高级（视觉对齐 + 延迟明细） | 已删（见下） |
/// | AI 对话设置 | 无（iOS 版没有 AI） |
///
/// ## 结构
///
/// 两边的**内容**是对齐的（Android 那边照着 iOS 改过一轮）：
/// 外观 / 返听 / 频率范围 / 回放，就这四组。
///
/// 样式各写各的：iOS 是 `NavigationStack` + `Form`，
/// Android 是底部 `ModalBottomSheet` 里的一列分组。
///
/// Android 那边多一层**子页**：AI 对话设置是设置面板里的一个子页
/// （iOS 没有 AI，所以没有这一层）。
///
/// ## 为什么没有「降噪」「人声增强」
///
/// Android 的返听区里还有「降噪」「人声增强」两个滑块，iOS 这边**没有**。
///
/// **准确的说法**（以前这里写得不准，容易让人以为 App 自己那套处理也没了）：
///
/// - 去掉的只是**滑块**。处理本身还在跑 ——
///   `VoiceProcessingChain` 里返听和回放都走共享核心的
///   `NoiseGateBridge` + `VoiceEnhancerBridge`，只是参数写死、用户调不了。
/// - iOS 用 `.voiceChat` 会话模式，**系统也**做了降噪 + AGC。
///   滑块之所以多余：再做一遍就是几套增益叠加（真机听感是「刺啦」的削波失真），
///   而且没人能分清「我调的那一档」和「系统调的那一档」。
///
/// 代价是明确的（`AudioSession.swift` 里写了，用户已确认接受）：
/// AGC 会把电平拉平，所以「环境响度」变成**相对值**，不再是绝对 dBFS。
///
/// Android 那边是**反过来**的：系统 AGC/NS 关着，只用 App 自己的处理。
/// 两边都真机量过，结论见 `docs/capture-modes.md`。
///
/// **音量滑块保留** —— 它是唯一还由 App 控制的增益。
///
/// 刻度是 0–100%，底下的增益是 1–4 倍 —— 见 [VolumeScale]。
/// 「150%」「400%」那种数字看着像坏了。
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
/// Android 的面板底部原来有一条脚注（「麦克风音频只在设备内存中流转，不落盘、不上传。」），
/// 现在那边也**没有**了 —— 两边一致：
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

    /// 音量滑块的刻度（0–100）。
    ///
    /// 模型里存的是**增益**（1–4 倍），界面上要的是刻度 ——
    /// 换算在 [VolumeScale]。
    private var volumeDisplay: Double {
        VolumeScale.display(forGain: model.monitorVolume)
    }

    /// 音量滑块的绑定（刻度 ↔ 增益）。
    private var volumeBinding: Binding<Double> {
        Binding(
            get: { VolumeScale.display(forGain: model.monitorVolume) },
            set: { model.monitorVolume = VolumeScale.gain(forDisplay: $0) }
        )
    }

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
                //
                // 这一节原来还有「降噪」「人声增强」两个滑块，已移除。
                //
                // 注意：**处理本身还在**（`VoiceProcessingChain` 里
                // `NoiseGateBridge` + `VoiceEnhancerBridge`），
                // 去掉的只是滑块 —— 原因见上面那段说明。
                //
                // **音量滑块保留** —— 它是唯一还由 App 控制的增益。
                //
                // 刻度是 0–100%，底下的增益是 1–4 倍 —— 见 [VolumeScale]。
                // 「150%」「400%」那种数字看着像坏了。
                Section("返听") {
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("音量")
                            Spacer()
                            Text("\(Int(volumeDisplay))%")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(value: volumeBinding, in: 0...VolumeScale.displayMax, step: 1)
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
                        // **两个滑块互斥**：下限不能超过上限 − 20 Hz。
                        // 之前各自独立，能拖成「400–100 Hz」倒置并持久化，
                        // 界面显示 400–100、曲线却按 100–400 画。
                        Slider(
                            value: Binding(
                                get: { model.rangeMin },
                                set: { model.rangeMin = min($0, model.rangeMax - 20) }
                            ),
                            in: 40...400,
                            step: 10
                        )
                    }
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("上限")
                            Spacer()
                            Text("\(Int(model.rangeMax)) Hz")
                                .foregroundStyle(palette.axisLabel)
                        }
                        Slider(
                            value: Binding(
                                get: { model.rangeMax },
                                set: { model.rangeMax = max($0, model.rangeMin + 20) }
                            ),
                            in: 100...1000,
                            step: 10
                        )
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
            // 面板打开期间暂停 30 Hz 的读数刷新 ——
            // 否则这个面板（它也是 `@ObservedObject model`）每秒会被重画 30 次，
            // 里面的分段控件会漏点击（真机反馈：回放窗口有时候点了切不过去）。
            // 见 `PinkVoiceModel.isSettingsSheetPresented`。
            .onAppear { model.setSettingsSheetPresented(true) }
            .onDisappear { model.setSettingsSheetPresented(false) }
    }
}
