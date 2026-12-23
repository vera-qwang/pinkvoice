import AVFoundation
import PinkVoiceCore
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
/// │   90–280 Hz            10 秒 · 对齐 42 ms        │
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
    /// 上一次的拖动位移（算增量用）。
    @State private var lastTranslation: CGFloat?

    /// 上一次的捏合倍率（算增量用）。
    @State private var lastMagnification: CGFloat?

    /// 曲线绘图区高度（平移时把像素换算成对数距离）。
    @State private var curveHeight: CGFloat = 300

    /// 「点格子听琴声」的提示。
    ///
    /// ## 为什么要有这个提示
    ///
    /// 左边的音名从外形上看就是坐标轴刻度 ——
    /// 不提示的话，用户根本不知道它能点。
    ///
    /// ## 为什么每次启动都闪一次（不记在 UserDefaults 里）
    ///
    /// 只在第一次提示的话，错过提示的人就永远不知道这个功能了。
    /// 每次启动闪 4 秒：第一次看到的人靠它知道，
    /// 已经知道的人扫一眼就过去了。
    @State private var showPianoHint = true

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
                // 纵向节奏统一成 **12 pt**：
                // 头部底内边距 8 + 这里 4 = 12（头 → 第一张卡）；
                // 卡片之间 VStack(spacing: 12) = 12；
                // 这里 0 + 控制条顶内边距 12 = 12（曲线卡 → 按钮）。
                .padding(.top, 4)

                controlBar(palette)
                    .padding(.horizontal, 16)
                    .padding(.top, 12)
                    // 底部 12 → 4：按钮整体往屏幕底边再落 8 pt（真机反馈
                    // 「开始监听还能往下一点」）。
                    .padding(.bottom, 4)
            }
        }
        .sheet(isPresented: $showSettings) {
            SettingsSheet(model: model)
        }
        .task {
            // 4 秒后收起「点格子听琴声」的提示。
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            showPianoHint = false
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
            // 标题**不参与压缩** ——
            // 蓝牙设备名可能很长（用户在「设置 → 蓝牙」里改的名字），
            // 挤不下时应该让**设备名**先截断（芯片里是 `…`），
            // 而不是把「PinkVoice」压扁。
            .fixedSize(horizontal: true, vertical: false)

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
    /// 只显示**输出到哪儿**（设备名），不显示状态。
    ///
    /// ## 为什么没有 ⚠ 图标
    ///
    /// 以前没接耳机时会在「扬声器」旁边加一个警告三角 ——
    /// 意思是「扬声器返听会啸叫，所以返听关着」。
    ///
    /// 但这个芯片说的是「**输出到哪儿**」，
    /// 塞一个状态图标进去就变成了两件事挤在一格：
    /// 用户看到「⚠ 扬声器」会以为扬声器**有问题**。
    ///
    /// 返听能不能用是**另一个问题** ——
    /// 它由「有没有耳机」决定，在设置面板的音量滑块那里说。
    private func deviceChip(_ palette: VoicePalette) -> some View {
        HStack(spacing: 4) {
            Text(deviceLabel)
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(palette.axisLabel)
                .lineLimit(1)
                .truncationMode(.tail)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(palette.surfaceVariant)
        )
        .onTapGesture { showSettings = true }
    }

    /// 设备芯片上的文字。
    ///
    /// ## 蓝牙为什么显示**设备名**
    ///
    /// 以前一律写「蓝牙」—— 插着 AirPods 和插着另一副耳机，
    /// 用户看到的字**一模一样**，根本不知道声音从哪儿出来。
    ///
    /// 现在蓝牙显示设备真名（路由端口的 `portName`，
    /// 用户在「设置 → 蓝牙」里改过名也算），
    /// 比如「AirPods Pro」「WH-1000XM5」。
    ///
    /// ## 为什么「扬声器」而不是「仅监测」
    ///
    /// 芯片这一格说的是**输出到哪儿**（设备），
    /// 不是「当前在干什么」——「仅监测」是状态，
    /// 放在这个位置会让人以为芯片在说功能。
    ///
    /// （iOS 上蓝牙输出由**系统**决定，App 不能自己切，
    /// 所以这里显示的就是系统此刻选中的那一副。）
    private var deviceLabel: String {
        model.output.name
    }

    // MARK: - 读数卡

    /// 读数卡：大音名 + 频率/音分 + 电平表 + 音分指针 + 三格统计。
    ///
    /// **这一块在曲线上面**（Android 版也是）——
    /// 唱的时候眼睛先看音名和音分，曲线是背景。
    private func readoutCard(_ palette: VoicePalette) -> some View {
        VStack(spacing: 6) {
            HStack(alignment: .center, spacing: 14) {
                // 大音名。按所在参考区着色：女声区粉、中性区粉、男声区蓝。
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
                    .frame(width: 8, height: 56)
            }

            CentsGauge(
                cents: model.displayCents,
                voiced: model.currentHz > 0,
                palette: palette
            )

            // **一行五格**统计：平均音高 / 音域 / 平均响度 / 响度范围 / 环境响度。
            //
            // 和 Android 的读数卡一样（见 `VoiceScreen.kt`）：
            // 格宽相等、值后面跟灰色单位；音域那格一行放不下音名 + 频率，
            // 所以频率放在音名**下面**一行。
            //
            // 行的对齐用 `.top`：音域那格多一行，靠顶对齐之后
            // 五个标签仍然在同一条基线上。
            HStack(alignment: .top, spacing: 0) {
                statChip(
                    label: "平均音高",
                    value: model.averageHz > 0 ? noteName(model.averageHz) : "—",
                    sub: model.averageHz > 0
                        ? "\(Int(model.averageHz.rounded())) Hz" : nil,
                    valueColor: model.averageHz > 0
                        ? bandColor(model.averageHz, palette)
                        : palette.primaryText,
                    palette: palette
                )
                .frame(maxWidth: .infinity)
                // 音域：两个音名**各按自己所在参考区上色** ——
                // 跨过 165 / 185 Hz 边界时一眼就能看出来（蓝 / 灰 / 粉）。
                // 频率放不下，另起一行。
                statChip(
                    label: "音域",
                    value: "—",
                    sub: model.p5Hz > 0 && model.p95Hz > 0
                        ? "\(Int(model.p5Hz.rounded()))–\(Int(model.p95Hz.rounded())) Hz" : nil,
                    richValue: model.p5Hz > 0 && model.p95Hz > 0
                        ? Text(noteName(model.p5Hz))
                            .foregroundColor(bandColor(model.p5Hz, palette))
                        + Text("–")
                            .foregroundColor(palette.primaryText)
                        + Text(noteName(model.p95Hz))
                            .foregroundColor(bandColor(model.p95Hz, palette))
                        : nil,
                    palette: palette
                )
                .frame(maxWidth: .infinity)
                statChip(
                    label: "平均响度",
                    value: dbValue(model.averageRms),
                    sub: model.averageRms > 0 ? "dB" : nil,
                    palette: palette
                )
                .frame(maxWidth: .infinity)
                // 响度范围：有声帧 P95 / P5 的比值 —— "说话时最响和最轻差多少"。
                statChip(
                    label: "响度范围",
                    value: model.loudnessRangeDb > 0
                        ? "\(Int(model.loudnessRangeDb.rounded()))" : "—",
                    sub: model.loudnessRangeDb > 0 ? "dB" : nil,
                    palette: palette
                )
                .frame(maxWidth: .infinity)
                statChip(
                    label: "环境响度",
                    value: dbValue(model.ambientRms),
                    sub: model.ambientRms > 0 ? "dB" : nil,
                    palette: palette
                )
                .frame(maxWidth: .infinity)
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
        .background(cardBackground(palette))
    }

    /// 音分读数文字（`+3 cent` / `-12 cent` / `未检出音高`）。
    private var centsLabel: String {
        guard model.currentHz > 0 else { return "未检出音高" }
        let c = Int(model.currentCents.rounded())
        return "\(c >= 0 ? "+" : "")\(c) cent"
    }

    /// 读数卡里的一格统计：**标签 / 值 / 单位**，固定三行。
    ///
    /// 三行是**固定**的（没有单位时填一个空格）—— 卡片高度必须恒定：
    /// 以前单位跟值挤一行、放不下才换行，于是「有数据 / 没数据」会让
    /// 整张卡片一高一低地跳。
    ///
    /// 需要**一段文字里多种颜色**时（音域的低端/高端各按音域上色），
    /// 用 [richValue] 传组合好的 [Text]，[value] 就不起作用。
    private func statChip(
        label: String,
        value: String,
        sub: String? = nil,
        valueColor: Color? = nil,
        richValue: Text? = nil,
        palette: VoicePalette
    ) -> some View {
        VStack(spacing: 2) {
            Text(label)
                .font(.system(size: 10))
                .foregroundStyle(palette.axisLabel)
            if let richValue {
                richValue.font(.system(size: 13, weight: .medium))
            } else {
                Text(value)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(valueColor ?? palette.primaryText)
            }
            /// 单位行永远占位：没有单位时用空格，卡片高度才不会跳。
            Text(sub ?? " ")
                .font(.system(size: 10))
                .foregroundStyle(palette.axisLabel)
        }
    }

    // MARK: - 曲线卡

    /// 曲线卡：曲线吃掉剩余空间，底部一行信息条。
    private func curveCard(_ palette: VoicePalette) -> some View {
        VStack(spacing: 0) {
            ZStack(alignment: .topLeading) {
                PitchCurveView(
                    pointsProvider: {
                        model.isReplaying ? model.replayCurvePoints : model.curvePoints
                    },
                    isRunning: model.state.isRunning,
                    windowSeconds: model.windowSecondsDouble,
                    range: model.frequencyRange,
                    currentHz: model.currentHz,
                    bandTransitionStartHz: model.transitionBandStartHz,
                    femaleBandStartHz: model.femaleBandStartHz,
                    transitionGradientStartHz: model.transitionGradientStartHz,
                    transitionGradientEndHz: model.transitionGradientEndHz,
                    voicedMinRms: model.voicedMinRms,
                    voicedClarity: model.voicedClarity,
                    palette: palette,
                    frozenNowNs: model.replayFreezeNs,
                    replayProgress: model.isReplaying ? model.replayProgress : nil,
                    replayCursorStart: model.replayCursorStart,
                    nowShiftNs: model.curveTimeShiftNs,
                    // 点左边的音名 → 播那个音（钢琴参考音）。
                    onNoteTap: { midi in model.playPianoNote(midi: midi) }
                )
                // 底部 8 pt 的标签留位在 PitchCurveView 的 plotRect 里
                // （axisBottomHeight），这里不再额外加下边距。
                .padding(.leading, 14)
                .padding(.trailing, 14)
                // 顶部保持 12 pt（和 Android 一致）——真机反馈的是底下留白大，
                // 不是要上面也空出来，**不要**加大这里去凑「居中」。
                .padding(.top, 12)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                // 量一下实际高度：平移要把像素换算成对数距离，得知道绘图区多高。
                .background(
                    GeometryReader { geo in
                        Color.clear
                            .onAppear { curveHeight = geo.size.height }
                            .onChange(of: geo.size.height) { _, h in curveHeight = h }
                    }
                )
                .contentShape(Rectangle())
                .gesture(
                    // 上下滑动 = **对数空间**平移（保持视觉跨度不变）。
                    //
                    // 之前是直接给上下限加固定 Hz 值（`高度 × 0.4`），
                    // 在频率轴（对数）上等价于"改变缩放"而不是"平移"——
                    // 90–300 往上拖 100 pt 会变成 41–232，看起来是放大了。
                    DragGesture(minimumDistance: 8)
                        .onChanged { value in
                            // translation 是**累计**位移，所以每帧的增量 = 本次 − 上次。
                            let previous = lastTranslation ?? 0
                            lastTranslation = value.translation.height
                            let dy = Double(value.translation.height - previous)
                            guard abs(dy) > 0.01 else { return }
                            model.panRange(deltaY: dy, height: curveHeight)
                        }
                        .onEnded { _ in lastTranslation = nil }
                )
                .simultaneousGesture(
                    // 双指捏合 = 缩放（文档和 design-spec 里一直写着，但之前**没实现**）。
                    MagnificationGesture()
                        .onChanged { scale in
                            // 用增量而不是绝对倍率，避免手势开始时的跳变。
                            let previous = lastMagnification ?? 1
                            lastMagnification = scale
                            let ratio = scale / max(previous, 0.01)
                            guard abs(ratio - 1) > 0.001 else { return }
                            model.zoomRange(scale: Double(ratio))
                        }
                        .onEnded { _ in lastMagnification = nil }
                )

                // 「点格子听琴声」的提示：浮在绘图区左上角。
                //
                // 为什么不放在底部信息条里：那一行已经装了
                // 「90–300 Hz (B2–D4)」和「10 秒」，
                // 再塞一句提示会把频率范围挤掉（窄屏上会折行）。
                if showPianoHint {
                    Text("点格子听琴声")
                        .font(.system(size: 11))
                        .foregroundStyle(palette.axisLabel)
                        // 别挡住格子上的点击 —— 提示只是一块文字。
                        .allowsHitTesting(false)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(palette.surface.opacity(0.88))
                        )
                        // 让开左边的音名列（22 pt）和顶部固定的「女声」标签。
                        .padding(.leading, 30)
                        .padding(.top, 28)
                }
            }

            // 底部信息条：频率范围 / 窗口秒数。
            //
            // ## 为什么删掉了「对齐 ≈ X ms」
            //
            // 那个数字是**系统报的估计值**（iOS 没有 Android 的
            // `AudioTimestamp`），而且**从来没有真的用在渲染上** ——
            // 曲线和读数都没按它偏移，显示它等于给用户一个
            // 看起来精确、实际不参与任何计算的数。
            //
            // 实测 AirPods 的回放延迟在这种用法下可以接受，
            // 这个数既没用又误导，删掉比留着好（见 `docs/ios-port.md` §9.3）。
            HStack(alignment: .center) {
                rangeChip(palette)
                Spacer()
                Text("\(model.windowSeconds) 秒")
                    .font(.system(size: 11))
                    .foregroundStyle(palette.axisLabel)
            }
            // 这一行的高度**显式钉死**（14 pt = 11 pt 字体的行盒）——
            // 别让它跟着字号/字体回退算出来的行盒走。
            //
            // 之前这一行只有约 17 pt（11 pt 字体的行盒 13 pt + 芯片
            // 自己的 2 pt 上下内边距），卡片底边又没再留白，
            // 文字下沿离底边只剩约 4 pt —— 真机上看像被卡片裁掉了半截。
            // 行高 14 pt，行底留 8 pt —— 绘图区底下那 8 pt 的标签留位
            // 是给最下面那条音名标签的（没有标签时就是白的），
            // 行底也留 8 pt，文字上下就一样宽（各 ~11 pt）。
            // 真机反馈过：要减的是**下边**的留白，不是把顶部撑大。
            .frame(height: 14)
            // 与绘图区左右边缘对齐：卡片内边距 14 + 坐标栏（左 22 / 右 26）。
            .padding(.leading, 36)
            .padding(.trailing, 40)
            .padding(.bottom, 8)
        }
        .background(cardBackground(palette))
    }

    /// 频率范围芯片。改过范围时变成「↺ 90–280 Hz」并可点复位。
    private func rangeChip(_ palette: VoicePalette) -> some View {
        let changed = !(abs(model.rangeMin - PinkVoiceModel.defaultRangeMin) < 0.5
                        && abs(model.rangeMax - PinkVoiceModel.defaultRangeMax) < 0.5)
        let lo = Int(model.rangeMin.rounded())
        let hi = Int(model.rangeMax.rounded())
        // 频率后面跟对应的音名（「125–389 Hz (B2–G4)」）——
        // 只用 Hz 看不出这两个数在音阶上的位置。
        let loNote = noteName(model.rangeMin)
        let hiNote = noteName(model.rangeMax)
        // 和读数卡的「音域」一样：低端 / 高端各按**自己所在的参考区**上色
        //（男声区蓝、中性区粉、女声区粉）—— 一眼能看出
        // 这个范围跨没跨过 165 / 185 Hz。
        let loColor = bandColor(model.rangeMin, palette)
        let hiColor = bandColor(model.rangeMax, palette)
        let chip = Text("\(lo)").foregroundColor(loColor)
            + Text("–").foregroundColor(palette.axisLabel)
            + Text("\(hi)").foregroundColor(hiColor)
            + Text(" Hz (").foregroundColor(palette.axisLabel)
            + Text(loNote).foregroundColor(loColor)
            + Text("–").foregroundColor(palette.axisLabel)
            + Text(hiNote).foregroundColor(hiColor)
            + Text(")").foregroundColor(palette.axisLabel)
        return HStack(spacing: 4) {
            if changed {
                // **不要**再用 ⟲（U+27F2）：SF Pro 里没有这个字，会回退到
                // Apple Symbols —— 那个字形只有数字的一半高（4.8 pt vs
                // 7.75 pt），真机看就是个「小点」。
                // ↺（U+21BA）是 SF Pro 自带的；9 pt 时墨迹高 24 px @3x，
                // 和 11 pt 的数字（同样 24 px）一样大。
                Text("↺")
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(palette.primaryInk)
            }
            chip
                .font(.system(size: 11, weight: changed ? .medium : .regular))
        }
            // 左侧**不垫 6 pt**：改过范围时 ↺ 的左缘要和绘图区左缘对齐
            // （HStack 的 leading 36 已经对上了）。右侧留 6 pt 做点击余量。
            .padding(.trailing, 6)
            .contentShape(Rectangle())
            .onTapGesture {
                guard changed else { return }
                model.rangeMin = PinkVoiceModel.defaultRangeMin
                model.rangeMax = PinkVoiceModel.defaultRangeMax
            }
    }

    // MARK: - 控制条

    /// 控制条：监听 / 回放 —— 一行。
    ///
    /// iOS 版（2026-12）**没有 AI 对话**，所以这一行只有两个按钮。
    /// Android 那边 AI 是这一行里的第三个图标；这边不适用。
    private func controlBar(_ palette: VoicePalette) -> some View {
        HStack(spacing: 8) {
            // 开始 / 停止监听。
            Button {
                withoutButtonAnimation {
                    if model.state.isRunning { model.stop() } else { model.start() }
                }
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
            .buttonStyle(ControlButtonStyle())

            // 回放：只在监听中才有意义（没录到东西可放）。
            if model.state.isRunning {
                Button {
                    withoutButtonAnimation {
                        if model.isReplaying { model.stopReplay() } else { model.startReplay() }
                    }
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
                .buttonStyle(ControlButtonStyle())
            }

        }
    }

    /// 控制条按钮的点击处理：**把动画关掉**。
    ///
    /// iOS 26 的 Button 会把 action 里的状态变化包进一个带弹簧动画的
    /// 事务：点「开始监听」之后，文案、图标、按钮宽度、以及旁边冒出来的
    /// 「回放」按钮会一起做形变/淡入淡出 —— 过渡中间能看到「停止监听」
    /// 和「开始监听」两层字叠在一起（真机截到的重影）。
    /// 状态切换本来就该是瞬时的；这里把事务的动画禁用掉。
    private func withoutButtonAnimation(_ body: () -> Void) {
        var transaction = Transaction()
        transaction.animation = nil
        transaction.disablesAnimations = true
        withTransaction(transaction, body)
    }

    /// 主按钮上的文字。
    private var buttonTitle: String {
        if model.state.isRunning { return "停止监听" }
        if model.micPermission != .granted { return "授予麦克风权限" }
        return "开始监听"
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

    /// 频率所在的参考区颜色。
    ///
    /// 165 Hz 以下男声区（蓝色）、165–185 Hz 中性区（蓝 → 粉渐变，音名粉色）、
    /// 185 Hz 及以上女声区（粉色）—— 和曲线上画出来的色带完全一致。
    ///
    /// 与 Android 版同源：两个边界都来自共享核心的 `VoiceBands`。
    private func bandColor(_ hz: Double, _ palette: VoicePalette) -> Color {
        palette.bandColor(
            for: hz,
            transitionBandStartHz: model.transitionBandStartHz,
            femaleBandStartHz: model.femaleBandStartHz
        )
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

    /// RMS → dB 的**数值**（不带单位，"dB" 由 `statChip` 的 suffix 补）。
    ///
    /// 和 Android 一样：值是主色、单位是灰色小字。
    /// 没数据（rms <= 0）时返回 "—"。
    private func dbValue(_ rms: Double) -> String {
        guard rms > 0 else { return "—" }
        let db = 20 * log10(rms)
        return "\(Int(max(db, -120).rounded()))"
    }
}

/// 控制条按钮的按下样式：按下时只压一点不透明度，**不做布局动画**。
///
/// 不用默认 Button 样式：iOS 26 的默认样式会给按钮的状态变化套上
/// 系统动画（见 `withoutButtonAnimation` 的说明）—— 文案/图标/宽度
/// 一切换，能看到新旧两层内容叠在一起。自定义样式完全接管视觉表现，
/// 状态变化是瞬时切换，按下时的反馈则由 `isPressed` 的不透明度给。
private struct ControlButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed ? 0.8 : 1)
    }
}
