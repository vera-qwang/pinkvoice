import SwiftUI
import PinkVoiceKit

/// 主页面（F0 监测页）。
///
/// iOS v1 **只有这一个页** —— Android 版的 F1/F2 共振峰页不做
/// （见 `docs/ios-port.md` 的范围说明）。
struct VoiceScreen: View {

    /// 模型。
    @ObservedObject var model: PinkVoiceModel

    /// 色板。
    @Environment(\.colorScheme) private var colorScheme

    /// 设置面板是否展开。
    @State private var showSettings = false

    /// 拖动开始时的频率范围（拖动过程中不改它）。
    ///
    /// 用它是为了**线性**平移 —— 见 `DragGesture` 那段注释。
    @State private var dragBase: (Double, Double)?

    var body: some View {
        let palette = VoicePalette.of(colorScheme)

        ZStack {
            background(palette)

            VStack(spacing: 0) {
                header(palette)
                Spacer(minLength: 8)
                curveCard(palette)
                Spacer(minLength: 8)
                statsRow(palette)
                Spacer(minLength: 8)
                readoutRow(palette)
                Spacer(minLength: 8)
                aiBar(palette)
                controlBar(palette)
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 12)
        }
        .sheet(isPresented: $showSettings) {
            SettingsSheet(model: model, palette: palette)
        }
    }

    // MARK: - 背景

    /// 背景（上下渐变）。
    private func background(_ palette: VoicePalette) -> some View {
        LinearGradient(
            colors: [palette.backgroundTop, palette.backgroundBottom],
            startPoint: .top,
            endPoint: .bottom
        )
        .ignoresSafeArea()
    }

    // MARK: - 顶栏

    /// 顶栏：标题 + 状态 + 设置按钮。
    private func header(_ palette: VoicePalette) -> some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 2) {
                Text("PinkVoice")
                    .font(.system(size: 22, weight: .bold))
                    .foregroundStyle(palette.primaryText)
                statusLine(palette)
            }

            Spacer()

            // 设备芯片：蓝牙 / 耳机 / 扬声器
            if model.state.isRunning {
                chip(model.output.displayName, palette: palette)
            }

            Button {
                showSettings = true
            } label: {
                Image(systemName: "gearshape")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(palette.primaryText)
                    .padding(8)
            }
            .accessibilityLabel("设置")
        }
        .padding(.top, 8)
    }

    /// 状态行（监听状态 / 提示）。
    private func statusLine(_ palette: VoicePalette) -> some View {
        Group {
            switch model.state {
            case .idle:
                Text("未监听")
                    .foregroundStyle(palette.axisLabel)
            case .running:
                if model.isMonitorOnly {
                    // 「仅监测」—— 没有耳机，不能返听。
                    Text("仅监测 · 没接耳机，不返听")
                        .foregroundStyle(palette.axisLabel)
                } else {
                    Text("监测中 · 返听已开")
                        .foregroundStyle(palette.axisLabel)
                }
            case .failed(let message):
                Text(message)
                    .foregroundStyle(palette.offTune)
                    .lineLimit(2)
            }
        }
        .font(.system(size: 12))
    }

    /// 小标签。
    private func chip(_ text: String, palette: VoicePalette) -> some View {
        Text(text)
            .font(.system(size: 11, weight: .medium))
            .foregroundStyle(palette.inkOnBrand)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Capsule().fill(palette.brandBlue))
    }

    // MARK: - 曲线

    /// 曲线卡片。
    private func curveCard(_ palette: VoicePalette) -> some View {
        VStack(spacing: 8) {
            PitchCurveView(
                points: model.curvePoints,
                windowSeconds: model.windowSecondsDouble,
                range: model.frequencyRange,
                currentHz: model.currentHz,
                palette: palette
            )
            // 可伸缩：小屏（iPhone SE）会被压矮，大屏撑高。
            // 练声时要一眼看全所有读数，所以宁可压曲线也不让它把别的挤出去。
            .frame(minHeight: 140, maxHeight: 240)
            .gesture(
                DragGesture(minimumDistance: 8)
                    .onChanged { value in
                        // 上下滑动平移。
                        //
                        // ## 必须记「拖动开始时的范围」
                        //
                        // `value.translation` 是**从按下那一刻算起的累计位移**，
                        // 不是每一帧的增量。
                        //
                        // 之前写成在**当前**范围上减 translation ——
                        // 每一帧都把整段位移再叠一次，位移越大叠得越多，
                        // 拖动会**指数级加速**，一下就飞出去了。
                        let base = dragBase ?? (model.rangeMin, model.rangeMax)
                        if dragBase == nil {
                            dragBase = base
                        }
                        // 往下拖 → 露出更高的频率（内容跟着手指走）。
                        let delta = Double(value.translation.height) * 0.4
                        let span = base.1 - base.0
                        var lo = base.0 + delta
                        let hiLimit = 1000.0
                        let loLimit = 40.0
                        // 整个跨度平移，别让上下限撞到边界后把跨度压扁。
                        lo = max(loLimit, min(hiLimit - span, lo))
                        model.rangeMin = lo
                        model.rangeMax = lo + span
                    }
                    .onEnded { _ in
                        dragBase = nil
                    }
            )

            // 频率范围提示 + 复位。
            HStack {
                Text("\(Int(model.rangeMin))–\(Int(model.rangeMax)) Hz")
                    .font(.system(size: 11))
                    .foregroundStyle(palette.axisLabel)
                Spacer()
                Button("复位") {
                    model.rangeMin = 80
                    model.rangeMax = 270
                }
                .font(.system(size: 11))
                .foregroundStyle(palette.primaryInk)
            }
        }
        .padding(12)
        .background(card(palette))
    }

    // MARK: - 窗口统计

    /// 窗口统计：平均音高 + 平均响度 + 峰值。
    ///
    /// 和曲线看的是**同一段窗口** —— 所以「曲线上的平均线」和
    /// 「这里的平均音高」永远对得上（Android 版是同一个口径）。
    private func statsRow(_ palette: VoicePalette) -> some View {
        HStack(spacing: 0) {
            statItem(
                label: "平均音高",
                value: model.averageHz > 0
                    ? String(format: "%.0f Hz", model.averageHz)
                    : "—",
                palette: palette
            )
            divider(palette)
            statItem(
                label: "平均响度",
                value: dbText(model.averageRms),
                palette: palette
            )
            divider(palette)
            statItem(
                label: "峰值",
                value: dbText(model.peakRms),
                palette: palette
            )
        }
        .padding(.vertical, 10)
        .background(card(palette))
    }

    /// 一项统计。
    private func statItem(
        label: String,
        value: String,
        palette: VoicePalette
    ) -> some View {
        VStack(spacing: 3) {
            Text(label)
                .font(.system(size: 11))
                .foregroundStyle(palette.axisLabel)
            Text(value)
                .font(.system(size: 15, weight: .medium, design: .rounded))
                .foregroundStyle(palette.primaryText)
        }
        .frame(maxWidth: .infinity)
    }

    /// 竖分隔线。
    private func divider(_ palette: VoicePalette) -> some View {
        Rectangle()
            .fill(palette.cardBorder)
            .frame(width: 1, height: 24)
    }

    /// RMS（0..1）→ dBFS 文本。
    ///
    /// 用 dBFS 而不是原始 RMS —— 对数刻度才符合听觉，
    /// 而且「-20 dBFS」比「0.1」好读得多。
    private func dbText(_ rms: Double) -> String {
        guard rms > 0 else { return "—" }
        let db = 20 * log10(rms)
        return String(format: "%.0f dB", max(db, -120))
    }

    // MARK: - 读数

    /// 读数行：音分指针 + 音名/频率 + 电平表。
    private func readoutRow(_ palette: VoicePalette) -> some View {
        HStack(alignment: .center, spacing: 12) {
            // 音分指针表
            VStack(alignment: .leading, spacing: 4) {
                Text("音分偏差")
                    .font(.system(size: 12))
                    .foregroundStyle(palette.axisLabel)
                CentsGauge(
                    cents: model.displayCents,
                    voiced: model.currentHz > 0,
                    palette: palette
                )
            }
            .frame(maxWidth: .infinity)

            // 音名 + 频率
            VStack(alignment: .trailing, spacing: 4) {
                Text("当前音高")
                    .font(.system(size: 12))
                    .foregroundStyle(palette.axisLabel)
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Text(model.currentNote.isEmpty ? "—" : model.currentNote)
                        .font(.system(size: 30, weight: .semibold, design: .rounded))
                        .foregroundStyle(palette.primaryText)
                    if model.currentHz > 0 {
                        Text(String(format: "%.0f Hz", model.currentHz))
                            .font(.system(size: 14))
                            .foregroundStyle(palette.axisLabel)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .trailing)

            // 电平表
            HStack(spacing: 6) {
                Text("电平")
                    .font(.system(size: 12))
                    .foregroundStyle(palette.axisLabel)
                    .rotationEffect(.degrees(-90))
                    .frame(width: 14, height: 14)
                    .opacity(0)
                LevelMeter(level: model.level, voiced: model.currentHz > 0, palette: palette)
                    .frame(height: 44)
            }
        }
        .padding(12)
        .background(card(palette))
    }

    // MARK: - AI 对话

    /// AI 对话条。
    ///
    /// 只有填了业务空间 ID 和 API Key 才显示 ——
    /// 没配置的时候显示一个「去设置」的提示，不占操作位。
    ///
    /// 和 Android 版一致：**接通才计费**，所以按钮写「接通 AI 对话」。
    @ViewBuilder
    private func aiBar(_ palette: VoicePalette) -> some View {
        let ai = model.ai
        HStack(spacing: 10) {
            // 状态点
            Circle()
                .fill(aiColor(ai.phase, palette))
                .frame(width: 8, height: 8)

            VStack(alignment: .leading, spacing: 1) {
                Text(aiTitle(ai))
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(palette.primaryText)
                if let error = ai.errorMessage {
                    Text(error)
                        .font(.system(size: 11))
                        .foregroundStyle(palette.offTune)
                        .lineLimit(1)
                }
            }

            Spacer()

            if ai.phase == ChatPhase.idle {
                Text("未接通")
                    .font(.system(size: 11))
                    .foregroundStyle(palette.axisLabel)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(card(palette))
        .contentShape(Rectangle())
        .onTapGesture {
            // 没配置就打开设置，配置过了就接通/挂断。
            if model.isAiConfigured {
                ai.toggleSession()
            } else {
                showSettings = true
            }
        }
    }

    /// AI 状态点的颜色。
    private func aiColor(_ phase: ChatPhase, _ palette: VoicePalette) -> Color {
        switch phase {
        case ChatPhase.live: return palette.inTune
        case ChatPhase.connecting: return palette.nearTune
        default: return palette.axisLabel.opacity(0.4)
        }
    }

    /// AI 条上的标题文字。
    private func aiTitle(_ ai: AiConversationController) -> String {
        if !model.isAiConfigured {
            return "AI 对话 · 点这里去配置"
        }
        switch ai.phase {
        case ChatPhase.live:
            return ai.aiSpeaking ? "AI 正在说话…" : "AI 对话中 · 点这里挂断"
        case ChatPhase.connecting:
            return "正在接通 AI…"
        default:
            return "AI 对话 · 点这里接通"
        }
    }

    // MARK: - 控制条

    /// 控制条：开始/停止 + 返听开关 + 窗口档位。
    private func controlBar(_ palette: VoicePalette) -> some View {
        HStack(spacing: 10) {
            Button {
                if model.state.isRunning {
                    model.stop()
                } else {
                    model.start()
                }
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: model.state.isRunning ? "stop.fill" : "mic.fill")
                    Text(model.state.isRunning ? "停止" : "开始监听")
                }
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(palette.inkOnBrand)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
                .background(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(palette.brandBlue)
                )
            }

            // 返听开关。
            //
            // 没接耳机时**禁用** —— 扬声器返听会啸叫，
            // 而且分析到的也是被延迟污染的声音。
            Button {
                model.monitoringEnabled.toggle()
            } label: {
                Image(systemName: model.monitoringEnabled ? "headphones" : "headphones")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(
                        model.canMonitor
                            ? (model.monitoringEnabled ? palette.primaryInk : palette.axisLabel)
                            : palette.axisLabel.opacity(0.4)
                    )
                    .frame(width: 48, height: 48)
                    .background(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .fill(palette.meterTrack)
                    )
            }
            .disabled(!model.canMonitor)
            .accessibilityLabel(model.monitoringEnabled ? "关闭返听" : "开启返听")

            // 回放按钮。
            //
            // 回放的是**内存里**最近的一段 —— 不落盘、不上传。
            // 回放期间曲线跟着回放走（眼睛和耳朵看的是同一段）。
            Button {
                if model.isReplaying {
                    model.stopReplay()
                } else {
                    model.startReplay()
                }
            } label: {
                Image(systemName: model.isReplaying ? "stop.fill" : "play.fill")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(
                        model.canReplay || model.isReplaying
                            ? palette.primaryInk
                            : palette.axisLabel.opacity(0.4)
                    )
                    .frame(width: 48, height: 48)
                    .background(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .fill(palette.meterTrack)
                    )
            }
            .disabled(!model.canReplay && !model.isReplaying)
            .accessibilityLabel(model.isReplaying ? "停止回放" : "回放最近 \(model.windowSeconds) 秒")

            // 窗口档位（和 Android 版一样是 10 / 20 / 30 秒）。
            Menu {
                ForEach([10, 20, 30], id: \.self) { seconds in
                    Button("\(seconds) 秒") {
                        model.windowSeconds = seconds
                    }
                }
            } label: {
                VStack(spacing: 2) {
                    Text("\(model.windowSeconds)")
                        .font(.system(size: 20, weight: .semibold, design: .rounded))
                    Text("秒窗口")
                        .font(.system(size: 10))
                }
                .foregroundStyle(palette.primaryText)
                .frame(width: 66)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(palette.meterTrack)
                )
            }
        }
        .padding(.top, 4)
    }

    /// 卡片背景。
    private func card(_ palette: VoicePalette) -> some View {
        RoundedRectangle(cornerRadius: 18, style: .continuous)
            .fill(Color.white.opacity(colorScheme == .dark ? 0.04 : 0.72))
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .stroke(palette.cardBorder, lineWidth: 1)
            )
    }
}
