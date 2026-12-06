import AVFoundation
import PinkVoiceKit
import SwiftUI

/// 主页面（F0 监测页）。
///
/// ## 结构跟 Android 版**逐块对齐**
///
/// ```
/// ┌ AppHeader ─────────── PinkVoice · 设备芯片 · 齿轮 ┐
/// ├ 读数卡 ─────────────────────────────────────────┤
/// │   大音名(50)  220 Hz / +3 cent        电平表      │
/// │   ── 音分指针表 ──                               │
/// │   平均音高 · 平均响度 · 峰值                      │
/// ├ 曲线卡（吃掉剩余空间）──────────────────────────┤
/// │   [曲线]                                         │
/// │   80–270 Hz            10 秒 · 对齐 42 ms        │
/// ├ 控制条 ─────────────────────────────────────────┤
/// │   [开始监听]  [回放]  [AI]                        │
/// └──────────────────────────────────────────────────┘
/// ```
///
/// 顺序、尺寸、颜色都对着 `apps/android/.../ui/` 抄 ——
/// 两端是同一个产品，长得不一样会让人以为是两个 App。
///
/// iOS v1 **只有 F0 这一页**（不做共振峰页），
/// 所以没有 Android 底部那个 F0 / F1F2 导航条 ——
/// 一个只有一格的底部导航比没有更怪。
struct VoiceScreen: View {

    /// 模型。
    @ObservedObject var model: PinkVoiceModel

    /// 色板。
    @Environment(\.colorScheme) private var colorScheme

    /// 设置面板是否展开。
    @State private var showSettings = false

    /// 拖动开始时的频率范围（拖动过程中不改它）。
    @State private var dragBase: (Double, Double)?

    var body: some View {
        let palette = VoicePalette.of(colorScheme)

        ZStack {
            LinearGradient(
                colors: [palette.backgroundTop, palette.backgroundBottom],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: 0) {
                header(palette)

                VStack(spacing: 12) {
                    readoutCard(palette)
                    curveCard(palette)
                    if case .failed(let message) = model.state {
                        Text(message)
                            .font(.system(size: 12))
                            .foregroundStyle(palette.offTune)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.top, 8)
                .padding(.bottom, 4)

                controlBar(palette)
                    .padding(.horizontal, 16)
                    .padding(.top, 4)
                    .padding(.bottom, 12)
            }
        }
        .sheet(isPresented: $showSettings) {
            SettingsSheet(model: model, palette: palette)
        }
    }

    // MARK: - 顶栏

    /// 顶栏：`Pink`（粉）+ `Voice`（中性）+ 设备芯片 + 齿轮。
    ///
    /// 标题分两色是 Android 版的做法 —— 用富文本拼，
    /// 而不是两段 `Text`（两段的基线会差一点点）。
    private func header(_ palette: VoicePalette) -> some View {
        HStack(spacing: 8) {
            (
                Text("Pink").foregroundColor(palette.trace)
                + Text("Voice").foregroundColor(palette.primaryText)
            )
            .font(.system(size: 19, weight: .bold))

            Spacer()

            deviceChip(palette)

            Button {
                showSettings = true
            } label: {
                Image(systemName: "gearshape")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(palette.axisLabel)
                    .frame(width: 42, height: 42)
            }
            .accessibilityLabel("设置")
        }
        .padding(.horizontal, 16)
        .padding(.top, 10)
        .padding(.bottom, 8)
    }

    /// 设备芯片。
    ///
    /// 没接耳机时显示「仅监测」并带一个警告图标 ——
    /// 因为那时**不会返听**（扬声器返听会啸叫）。
    private func deviceChip(_ palette: VoicePalette) -> some View {
        HStack(spacing: 4) {
            if !model.canMonitor {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.system(size: 11))
                    .foregroundStyle(palette.axisLabel)
            }
            Text(deviceLabel)
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(palette.axisLabel)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(palette.surfaceVariant)
        )
        .onTapGesture { showSettings = true }
    }

    /// 设备芯片上的文字（口径与 Android 的 `DeviceChip` 一致）。
    private var deviceLabel: String {
        switch model.output {
        case .bluetooth: return "蓝牙"
        case .wired: return "有线"
        case .speaker: return "仅监测"
        case .other: return "未知"
        }
    }

    // MARK: - 读数卡

    /// 读数卡：大音名 + 频率/音分 + 电平表 + 音分指针 + 三格统计。
    ///
    /// **这一块在曲线上面**（Android 版也是）——
    /// 唱的时候眼睛先看音名和音分，曲线是背景。
    private func readoutCard(_ palette: VoicePalette) -> some View {
        VStack(spacing: 6) {
            HStack(alignment: .center, spacing: 14) {
                // 大音名。按所在音域着色：女声区粉、男声区蓝、之外灰。
                Text(model.currentHz > 0 ? model.currentNote : "—")
                    .font(.system(size: 50, weight: .bold))
                    .foregroundStyle(
                        model.currentHz > 0
                            ? bandColor(model.currentHz, palette)
                            : palette.axisLabel
                    )
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)

                VStack(alignment: .leading, spacing: 2) {
                    Text(model.currentHz > 0
                         ? "\(Int(model.currentHz.rounded())) Hz"
                         : "静音")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(palette.primaryText)
                    Text(centsLabel)
                        .font(.system(size: 13))
                        .foregroundStyle(centsColor(model.currentCents, palette))
                }

                Spacer(minLength: 8)

                LevelMeter(level: model.level, voiced: model.currentHz > 0, palette: palette)
                    .frame(width: 8, height: 72)
            }

            CentsGauge(
                cents: model.displayCents,
                voiced: model.currentHz > 0,
                palette: palette
            )

            // 三格统计：这段时间的整体情况。
            HStack(alignment: .center) {
                statChip(
                    label: "平均音高",
                    value: model.averageHz > 0 ? noteName(model.averageHz) : "—",
                    suffix: model.averageHz > 0
                        ? "\(Int(model.averageHz.rounded())) Hz" : nil,
                    valueColor: model.averageHz > 0
                        ? bandColor(model.averageHz, palette)
                        : palette.primaryText,
                    palette: palette
                )
                Spacer()
                statChip(
                    label: "平均响度",
                    value: dbText(model.averageRms),
                    palette: palette
                )
                Spacer()
                statChip(
                    label: "峰值",
                    value: dbText(model.peakRms),
                    palette: palette
                )
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 14)
        .background(cardBackground(palette))
    }

    /// 音分读数文字（`+3 cent` / `-12 cent` / `未检出音高`）。
    private var centsLabel: String {
        guard model.currentHz > 0 else { return "未检出音高" }
        let c = Int(model.currentCents.rounded())
        return "\(c >= 0 ? "+" : "")\(c) cent"
    }

    /// 读数卡里的一格统计。
    private func statChip(
        label: String,
        value: String,
        suffix: String? = nil,
        valueColor: Color? = nil,
        palette: VoicePalette
    ) -> some View {
        VStack(spacing: 2) {
            Text(label)
                .font(.system(size: 10))
                .foregroundStyle(palette.axisLabel)
            HStack(spacing: 3) {
                Text(value)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(valueColor ?? palette.primaryText)
                if let suffix {
                    Text(suffix)
                        .font(.system(size: 10))
                        .foregroundStyle(palette.axisLabel)
                }
            }
        }
    }

    // MARK: - 曲线卡

    /// 曲线卡：曲线吃掉剩余空间，底部一行信息条。
    private func curveCard(_ palette: VoicePalette) -> some View {
        VStack(spacing: 0) {
            PitchCurveView(
                points: model.curvePoints,
                windowSeconds: model.windowSecondsDouble,
                range: model.frequencyRange,
                currentHz: model.currentHz,
                palette: palette
            )
            // 下边距给最下面那条音名标签留位（和 Android 一样只留 2）。
            .padding(.leading, 14)
            .padding(.trailing, 14)
            .padding(.top, 12)
            .padding(.bottom, 2)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 8)
                    .onChanged { value in
                        // `translation` 是**累计**位移 ——
                        // 必须从「拖动开始时」的范围算，不能每帧在当前范围上叠。
                        let base = dragBase ?? (model.rangeMin, model.rangeMax)
                        if dragBase == nil { dragBase = base }
                        let delta = Double(value.translation.height) * 0.4
                        let span = base.1 - base.0
                        var lo = base.0 + delta
                        lo = max(40, min(1000 - span, lo))
                        model.rangeMin = lo
                        model.rangeMax = lo + span
                    }
                    .onEnded { _ in dragBase = nil }
            )

            // 底部信息条：频率范围 / 窗口秒数 / 对齐值。
            HStack(alignment: .center) {
                rangeChip(palette)
                Spacer()
                HStack(spacing: 10) {
                    Text("\(model.windowSeconds) 秒")
                        .font(.system(size: 11))
                        .foregroundStyle(palette.axisLabel)
                    Text("对齐 \(Int(model.estimatedLatencyMs.rounded())) ms")
                        .font(.system(size: 11))
                        .foregroundStyle(palette.axisLabel)
                }
            }
            // 与绘图区左缘对齐：卡片内边距 14 + 坐标栏 22。
            .padding(.leading, 36)
            .padding(.trailing, 16)
        }
        .background(cardBackground(palette))
    }

    /// 频率范围芯片。改过范围时变成「⟲ 80–270 Hz」并可点复位。
    private func rangeChip(_ palette: VoicePalette) -> some View {
        let changed = !(abs(model.rangeMin - 80) < 0.5 && abs(model.rangeMax - 270) < 0.5)
        let lo = Int(model.rangeMin.rounded())
        let hi = Int(model.rangeMax.rounded())
        return Text(changed ? "⟲ \(lo)–\(hi) Hz" : "\(lo)–\(hi) Hz")
            .font(.system(size: 11, weight: changed ? .medium : .regular))
            .foregroundStyle(changed ? palette.primaryInk : palette.axisLabel)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .contentShape(Rectangle())
            .onTapGesture {
                guard changed else { return }
                model.rangeMin = 80
                model.rangeMax = 270
            }
    }

    // MARK: - 控制条

    /// 控制条：监听 / 回放 / AI —— 一行。
    ///
    /// 和 Android 版一样，**AI 是这一行里的一个图标**，
    /// 不是单独一条横栏：语音对话是「边练边说」的事，
    /// 界面上的位置也该在同一个操作区里。
    private func controlBar(_ palette: VoicePalette) -> some View {
        HStack(spacing: 8) {
            // 开始 / 停止监听。
            Button {
                if model.state.isRunning { model.stop() } else { model.start() }
            } label: {
                HStack(spacing: 8) {
                    if model.state.isRunning {
                        // 停止：一个小方块（和 Android 的 StopGlyph 一致）。
                        RoundedRectangle(cornerRadius: 3)
                            .fill(palette.axisLabel)
                            .frame(width: 9, height: 9)
                    } else {
                        Circle()
                            .fill(palette.inkOnBrand)
                            .frame(width: 10, height: 10)
                    }
                    Text(buttonTitle)
                        .font(.system(size: 15, weight: .semibold))
                }
                .foregroundStyle(
                    model.state.isRunning ? palette.axisLabel : palette.inkOnBrand
                )
                .frame(maxWidth: .infinity)
                .frame(height: 54)
                .background(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(model.state.isRunning ? palette.surfaceVariant : palette.brandBlue)
                )
            }

            // 回放：只在监听中才有意义（没录到东西可放）。
            if model.state.isRunning {
                Button {
                    if model.isReplaying { model.stopReplay() } else { model.startReplay() }
                } label: {
                    Text(model.isReplaying ? "■ 停止" : "▶ 回放")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(
                            model.isReplaying ? palette.inkOnBrand : palette.axisLabel
                        )
                        .frame(width: 84, height: 54)
                        .background(
                            RoundedRectangle(cornerRadius: 16, style: .continuous)
                                .fill(model.isReplaying ? palette.brandBlue : palette.surfaceVariant)
                        )
                }
            }

            // AI 对话：图标 + 一行状态小字。
            VStack(spacing: 2) {
                Button {
                    if model.isAiConfigured {
                        model.ai.toggleSession()
                    } else {
                        showSettings = true
                    }
                } label: {
                    Image(systemName: model.ai.phase == ChatPhase.live
                          ? "stop.fill" : "mic.fill")
                        .font(.system(size: 17, weight: .medium))
                        .foregroundStyle(
                            model.ai.phase == ChatPhase.live
                                ? palette.primaryInk : palette.axisLabel
                        )
                        .frame(width: 54, height: 54)
                }
                .accessibilityLabel(model.ai.phase == ChatPhase.live
                                    ? "结束 AI 对话" : "开始 AI 对话")

                Text(aiStatusText)
                    .font(.system(size: 10))
                    .foregroundStyle(palette.axisLabel)
                    .lineLimit(1)
            }
        }
    }

    /// 主按钮上的文字。
    private var buttonTitle: String {
        if model.state.isRunning { return "停止监听" }
        if model.micPermission != .granted { return "授予麦克风权限" }
        return "开始监听"
    }

    /// AI 那一格下面的状态小字。
    private var aiStatusText: String {
        if !model.isAiConfigured { return "去配置" }
        switch model.ai.phase {
        case ChatPhase.live: return model.ai.aiSpeaking ? "说话中" : "对话中"
        case ChatPhase.connecting: return "接通中"
        default: return "AI 对话"
        }
    }

    // MARK: - 小工具

    /// 卡片背景：底色 + 1pt 描边（和 Android 的 `Card` 一样）。
    private func cardBackground(_ palette: VoicePalette) -> some View {
        RoundedRectangle(cornerRadius: 22, style: .continuous)
            .fill(palette.surface)
            .overlay(
                RoundedRectangle(cornerRadius: 22, style: .continuous)
                    .stroke(palette.cardBorder, lineWidth: 1)
            )
    }

    /// 频率所在的音域颜色。
    ///
    /// **女声区优先**：E3（164.81 Hz）本身归粉色区 ——
    /// 和曲线上色带的边界是同一个判定（`VoiceBands.isFemaleBand`）。
    private func bandColor(_ hz: Double, _ palette: VoicePalette) -> Color {
        if model.isFemaleBand(hz) {
            return palette.trace
        }
        if hz >= 80 {
            return palette.primaryInk
        }
        return palette.axisLabel
    }

    /// 音分的颜色（±10 绿、±25 黄、再往外红）。
    private func centsColor(_ cents: Double, _ palette: VoicePalette) -> Color {
        guard model.currentHz > 0 else { return palette.axisLabel }
        let a = abs(cents)
        if a <= 10 { return palette.inTune }
        if a <= 25 { return palette.nearTune }
        return palette.offTune
    }

    /// 频率 → 音名（走共享核心的 `PitchMath`，和 Android 同一份实现）。
    private func noteName(_ hz: Double) -> String {
        model.noteName(for: hz)
    }

    /// RMS → dB 文本。
    private func dbText(_ rms: Double) -> String {
        guard rms > 0 else { return "— dB" }
        let db = 20 * log10(rms)
        return "\(Int(max(db, -120).rounded())) dB"
    }
}
