import SwiftUI

/// 设置面板。
///
/// ## 与 Android 版的对应
///
/// | Android | iOS |
/// |---|---|
/// | 外观（跟随系统/浅色/深色） | ✓ |
/// | 降噪滑块 | Phase 4（iOS v1 先不做 —— 返听降噪要动播放链路） |
/// | 回放窗口（10/20/30 秒） | ✓ |
/// | 高级（视觉对齐 + 诊断值） | Phase 4 |
/// | AI 对话设置 | Phase 5 |
///
/// 隐私脚注的口径与 Android 版**逐字一致**。
struct SettingsSheet: View {

    /// 模型。
    @ObservedObject var model: PinkVoiceModel

    /// 色板。
    let palette: VoicePalette

    /// 关闭。
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        // `NavigationStack` 是 iOS 16+；macOS 12 只有老的 `NavigationView`。
        //
        // 分成两个分支是为了让**本地类型检查**能跑通（用的是 macOS SDK）——
        // 而 `#if` 的假分支不做类型检查，所以 iOS 那边
        // 由 CI 的 xcodebuild build 照常验。
        #if os(iOS)
        NavigationStack {
            formContent
        }
        #else
        NavigationView {
            formContent
        }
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

                // ---- 高级 ----
                Section {
                    HStack {
                        Text("视觉对齐")
                        Spacer()
                        // **必须**标「估计值」——
                        // iOS 没有 Android 的 AudioTimestamp 那种实测手段，
                        // inputLatency/outputLatency 是系统报的，蓝牙下尤其不准。
                        Text("≈ \(Int(model.estimatedLatencyMs)) ms（估计值）")
                            .foregroundStyle(palette.axisLabel)
                    }
                    Text("这是系统报的采集+播放延迟，不是实测值。蓝牙耳机的实际延迟通常比它大。")
                        .font(.system(size: 11))
                        .foregroundStyle(palette.axisLabel)
                } header: {
                    Text("高级")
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

                // ---- AI ----
                Section {
                    Toggle("AI 语音对话", isOn: $model.aiEnabled)
                    if model.aiEnabled {
                        TextField("业务空间 ID", text: $model.aiWorkspaceId)
                            #if os(iOS)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            #endif
                        SecureField("API Key", text: $model.aiApiKey)
                            #if os(iOS)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            #endif
                        Picker("音色", selection: $model.aiVoice) {
                            ForEach(model.aiVoices, id: \.id) { voice in
                                Text(voice.label).tag(voice.id)
                            }
                        }
                    }
                } header: {
                    Text("AI 对话")
                } footer: {
                    // 隐私：iOS 没有「系统级禁止联网」，靠这几条可审计的承诺。
                    // 与 Android 版的措辞一致。
                    Text("只有你主动接通时，音频才会发往你填写的服务地址。API Key 存在系统钥匙串里，不进备份、不跨设备同步。")
                        .font(.system(size: 11))
                }

                // ---- 隐私 ----
                Section {
                    Text("麦克风音频只在设备内存中流转，不落盘、不上传。")
                        .font(.system(size: 13))
                        .foregroundStyle(palette.axisLabel)
                } header: {
                    Text("隐私")
                } footer: {
                    // App Store 审核红线：iOS App 里**不能**出现引导下载
                    // Android 版的文案（3.1.1 / 4.2）。
                    // 跨平台的说明只放仓库 README。
                    Text("iOS 没有「系统级禁止联网」这种机制，隐私边界靠上面这几条可审计的承诺。")
                        .font(.system(size: 11))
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
