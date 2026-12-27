import SwiftUI
import PinkVoiceCore

/// 曲线上的一点。
struct CurvePoint {
    /// 频率（Hz）。0 = 这一帧没检出音高（画成断开的点）。
    let hz: Double
    /// 清晰度（0..1）。低于 0.3 的帧不画（和 Android 版同一把尺子）。
    let clarity: Double

    /// 标成"无声"（丢掉过短的段时用）。
    var asUnvoiced: CurvePoint {
        CurvePoint(hz: 0, clarity: 0, rms: 0, timeNs: timeNs)
    }

    /// 这一帧的 RMS 电平。
    ///
    /// 光看清晰度不够：环境里 ~100 Hz、-68 dBFS 的嗡嗡声（空调/风扇）
    /// 也能通过清晰度门槛，被画成一条一直在响的线。
    /// 所以画线时还要过 `voicedMinRms` 这道电平门（和读数同一个判据）。
    let rms: Double
    /// **绝对**时间戳（纳秒，墙钟）。
    ///
    /// ## 为什么存绝对时刻，而不是「几秒前」
    ///
    /// 「几秒前」是**相对某个瞬间**算出来的 ——
    /// 那个瞬间一换，所有点的横坐标就全变了。
    ///
    /// 曲线要按**显示帧的时刻**来算横坐标
    /// （这样滚动才是匀速的，见 `PitchCurveView` 的 `TimelineView`），
    /// 所以点自己得带着**绝对时刻**，横坐标在绘制的那一刻现算。
    let timeNs: Int64
}

/// 音高曲线。
///
/// ## 和 Android 版对齐的几件事
///
/// 1. **频率轴是对数的** —— 人耳对音高是等比感知的。
///    横轴是时间，纵轴是频率（半音格）。
/// 2. **参考区有三段** —— 165 Hz 以下是蓝色（男声区），
///    165–185 Hz 是蓝 → 粉渐变（中性区），185 Hz 及以上是粉色（女声区）。
///    边界归上方的区：正好 165 Hz 算中性区，正好 185 Hz 算女声区。
/// 3. **半音辅助线** —— 每 12 个半音一条主线，中间每 1 个半音一条淡线。
/// 4. **视野可以滑动和缩放** —— 上下滑动平移、双指捏合缩放。
/// 5. **音高刻度**：**左边一列音名（C4、B3…），右边一列频率（262、247…）**。
///    没有这两列，曲线上的高度就没法读成「哪个音」——
///    只剩「比刚才高还是低」。
///
/// ## 为什么分成静态层和动态层
///
/// 和 Android 版一样（见 `PitchCurve.kt`）：
///
/// - **静态层**（`PitchAxisLayer`）：色带、辅助线、音高刻度。
///   只在**频率范围或配色变了**的时候才重画 ——
///   它要排文字（音名、频率），那是最贵的一步。
/// - **动态层**：曲线本体 + 当前音高指示。没有文字，便宜得多。
///
/// 分开的理由：**曲线每 30 帧就要重画一次**（分析结果一直在更新），
/// 如果文字也跟着重排，每次都是白花的钱。
/// 静态层单独做成 `Equatable` 的视图，SwiftUI 就会在输入没变时
/// **跳过它** —— 切主题时也就只重画一次。
///
/// ## 为什么用 `TimelineView` 而不是定时器
///
/// 曲线的**滚动**必须跟着屏幕的刷新走。
///
/// 之前是用 `Timer`（30 Hz）刷新整个界面，曲线跟着一起重画：
/// - 定时器**不对齐**屏幕的刷新时刻 → 每一帧的间隔有抖动 → 看起来「一顿一顿」；
/// - 而且曲线数据是 `@Published`，每次刷新都让**整屏**重新算一遍。
///
/// 现在改成和 Android 版一样的结构
/// （Android 是 `withFrameNanos` + 只让曲线这一层重绘）：
/// - `TimelineView(.animation)` → **对齐 vsync**，滚动匀速；
/// - 曲线数据**不走 `@Published`**，绘制时现取 →
///   读数卡那些文字**不会**被曲线拖着每帧重排；
/// - 停止监听时不重绘（Android 那边实测：空转的心跳能吃掉 90% CPU）。
///
/// ## 为什么曲线会断
///
/// 断点的三条规则（和 Android 版一字不差）：
/// 没检出音高的帧、清晰度不够的帧、以及**中间空了一段**（> 120 ms）
/// —— 都不连线。
///
/// 前两条不连，看起来才不像程序坏了；
/// 第三条最容易漏：只按音高断的话，两个音之间会连起一条竖线，
/// 整条曲线看着像一堆竖直的尖峰，而不是一个个音。
struct PitchCurveView: View {

    /// 取曲线数据（**绘制时现取**）。
    ///
    /// ## 为什么是闭包而不是数组
    ///
    /// 数组要是 `@Published`，每次更新都会让**整个界面**重算
    /// （读数卡、按钮、设置……全都要重新 diff 一遍）。
    /// 曲线每帧都在动，不能拖着整屏一起动。
    ///
    /// Android 版是同样的道理：
    /// 数据由引擎线程写，**不走 Compose 状态**，
    /// 绘制时直接去历史环里读。
    let pointsProvider: () -> [CurvePoint]
    /// 正在监听吗？停止时不重绘（省 CPU）。
    let isRunning: Bool

    /// 显示窗口（秒）。
    let windowSeconds: Double

    /// 当前频率范围（Hz）。
    let range: ClosedRange<Double>

    /// 当前音高（Hz）。0 = 没检出。
    let currentHz: Double

    /// 中性区下界（Hz，含）。由模型从共享核心的 `VoiceBands` 取来。
    ///
    /// 不在这个文件里写死 —— 之前这里有个 `164.81` 字面量，
    /// 而核心里有 `VoiceBands`，两个数字各改各的迟早对不上。
    let bandTransitionStartHz: Double

    /// 女声区下界（Hz，含）。也由模型从共享核心取来。
    let femaleBandStartHz: Double

    /// 背景渐变的可见下界（Hz）：160，比判定边界外扩 5 Hz。
    let transitionGradientStartHz: Double

    /// 背景渐变的可见上界（Hz）：190。
    let transitionGradientEndHz: Double

    /// 「有声」的最低电平（RMS）—— 和读数、和统计同一个判据。
    let voicedMinRms: Double

    /// 「有声」的清晰度阈值（也来自共享核心）。
    let voicedClarity: Double

    /// 主色板。
    let palette: VoicePalette

    /// 回放时冻结横轴的时刻；nil = 正常实时滚动。
    var frozenNowNs: Int64? = nil

    /// 回放进度（0...1）；nil = 不在回放，不画游标。
    var replayProgress: Double? = nil

    /// 游标在绘图区里的起点（0...1）。实际录音短于设置窗口时，曲线只占右侧。
    var replayCursorStart: Double = 0

    /// 显示时间轴的累计平移量（纳秒）；实时画面用 `now - shift`。
    ///
    /// **绘制那一刻现取**（不是 @Published）——
    /// 采集线程换平移量之后要派回主线程才更新 @Published，
    /// 中间会**落后一帧**：那一帧用旧平移量算右边界 → 曲线跳一下。
    var shiftProvider: () -> Int64 = { 0 }
    /// 输出延迟补偿（纳秒）—— 让横轴右边界对应「你现在听到」的那一刻。
    var outputOffsetProvider: () -> Int64 = { 0 }

    /// 冻结时的横轴右边界（纳秒）；nil = 没冻结。
    ///
    /// ## 为什么需要它
    ///
    /// 墙钟一直在走，而数据是**冻结**的（弹参考音时不写历史）。
    /// 只用墙钟的话，冻结的曲线会**一直往左滑** ——
    /// 看着像「曲线没停住」，其实数据一动没动。
    ///
    /// 所以冻结期间把右边界**钉住**在一个固定时刻，曲线就真的停住。
    ///
    /// ## 为什么不用「数据时间」当右边界
    ///
    /// iOS 的采集是**成批**送进来的（一次 4800 帧 = 100 ms，
    /// 拆成 21 ms 的小块灌进分析器，但历史是**一次写完 100 ms** 的）。
    /// 用数据时间当右边界，曲线就会每 100 ms 整条跳 7 px —— 那就是「卡顿」。
    ///
    /// 墙钟 + 冻结锚点，两个都要：
    /// 平时用墙钟（匀速、顺滑），冻结时钉住（停住）。
    var freezeAnchorProvider: () -> Int64? = { nil }

    /// 点左边的音名时的回调（参数是 MIDI 号）。
    ///
    /// nil = 不可点（默认）。
    ///
    /// ## 可点的音
    ///
    /// 左轴只标自然音（全标高太挤、太丑）。但**整块格子区域都可点**：
    /// 点任意 y 都会取最近的半音 —— 升号（F#3…）虽然不标名字，
    /// 点它那一格照样有声音。
    var onNoteTap: ((Int32) -> Void)? = nil

    /// 刚刚点过的音（MIDI 号）—— 高亮它。
    @State private var highlightedMidi: Int32?

    /// 高亮的不透明度（1 = 刚点亮，0 = 已淡出）。
    ///
    /// 参考音一响，就把**它那一整条格子**点亮再淡出 ——
    /// 像钢琴键被按下去又弹起来。手指离开后高亮还在，
    /// 所以用户知道自己刚刚听到的是哪个音。
    @State private var highlightOpacity: Double = 0

    /// 推进淡出的定时任务（点新的音就取消重开）。
    @State private var fadeTask: Task<Void, Never>?

    /// 绘图区（整个曲线视图）的高度 —— 点左轴时按 y 换算音名要用。
    @State private var axisHeight: CGFloat = 0

    var body: some View {
        if let frozenNowNs {
            // 回放：横轴冻在开始回放的那一刻，不再按墙钟往左滚。
            // 进度变化由 `replayProgress` 驱动重绘，画一条竖直的播放游标。
            layers(nowNs: frozenNowNs, frameDate: nil)
        } else if isRunning {
            // 对齐 vsync 的重绘（Android 版是 `withFrameNanos`）。
            //
            // 限速 30 fps：iPhone 15 Pro Max 是 120 Hz 屏，
            // 不限速就是每秒 120 次重画 —— 曲线用不着那么快，
            // 而且每次都要重排 600 多个点的路径。
            TimelineView(.animation(minimumInterval: 1.0 / 30.0)) { context in
                layers(nowNs: anchorNowNs(), frameDate: context.date)
            }
        } else {
            // 停止监听：不重绘，留最后一帧。
            //
            // 空转的心跳在真机上很贵（Android 那边实测过：能吃掉 90% CPU）。
            layers(nowNs: anchorNowNs(), frameDate: nil)
        }
    }

    /// 横轴的右边界。
    ///
    /// 冻结时钉在 `freezeAnchorNs`（不动）；否则按墙钟走（匀速、顺滑），
    /// 再减掉**输出延迟**（让右边界对应「你现在听到」的那一刻）。
    ///
    /// ⚠️ 这三个公式（实时 / 冻结 / 回放）**必须完全一致**，
    /// 否则从一种状态切到另一种时曲线会跳一截。
    /// 模型的 `curveAxisEndNs` 是同一套公式的诊断版本。
    private func anchorNowNs() -> Int64 {
        if let frozen = freezeAnchorProvider() { return frozen }
        return AudioEngine.nowNs() - shiftProvider() - outputOffsetProvider()
    }

    /// 两层叠加：静态的坐标轴 + 动态的曲线。
    ///
    /// - Parameter frameDate: 这一帧的时刻；nil = 静止状态（停止监听）。
    private func layers(nowNs: Int64, frameDate: Date?) -> some View {
        #if DEBUG
        // —— 诊断：曲线实际跑到多少帧/秒 ——
        // 请求 30 fps ≠ 真能跑 30 fps（主线程被占住就会掉）。
        //
        // 用**引用类型**计数：`View` 是值类型，
        // 在闭包里改不了自己的存储属性。
        if let frameDate {
            curveFrameDiag.count += 1
            if let last = curveFrameDiag.last {
                if frameDate.timeIntervalSince(last) >= 1.0 {
                    NSLog("[PVPerf] curveFPS=%.1f",
                          Double(curveFrameDiag.count) / frameDate.timeIntervalSince(last))
                    curveFrameDiag.last = frameDate
                    curveFrameDiag.count = 0
                }
            } else {
                curveFrameDiag.last = frameDate
                curveFrameDiag.count = 0
            }
        }
        #endif

        return ZStack {
            // 静态层：色带 / 辅助线 / 音高刻度。
            //
            // **放在 `TimelineView` 外面** —— 它在 `body` 里只构造一次，
            // 曲线每帧重绘时不会跟着重排文字。
            //
            // ## 之前为什么等于没做
            //
            // `PitchAxisLayer` 声明了 `Equatable`，注释也写着「输入没变就跳过」，
            // 但它被放在 `TimelineView` 的闭包里 —— **每次重绘都重新构造**，
            // 而 SwiftUI 的 `Equatable` 只有配合 `.equatable()`（或
            // `EquatableView`）才会跳过 body。全仓一个 `.equatable()` 都没有，
            // 所以「静态层只在范围/配色变化时才重画」这个设计目标一直没实现，
            // 每帧都在重排音名和频率文字（那是最贵的一步）。
            PitchAxisLayer(
                range: range,
                bandTransitionStartHz: bandTransitionStartHz,
                femaleBandStartHz: femaleBandStartHz,
                transitionGradientStartHz: transitionGradientStartHz,
                transitionGradientEndHz: transitionGradientEndHz,
                palette: palette,
                highlightedMidi: highlightedMidi,
                highlightOpacity: highlightOpacity
            )
            .equatable()

            // 动态层：曲线本体 + 当前音高指示（没有文字，每帧重画也不贵）。
            Canvas { context, size in
                let plot = plotRect(in: size)
                drawCurve(context: context, plot: plot, nowNs: nowNs)
                // 回放时当前读数不是“此刻听到”的音高，隐藏实时指示，改画播放游标。
                if let replayProgress {
                    drawReplayCursor(context: context, plot: plot, progress: replayProgress)
                } else {
                    drawCurrentMarker(context: context, plot: plot)
                }
            }
        }
        // **整块格子都能点** —— 点 y 所在的最近半音，播那个音（钢琴参考音）。
        //
        // 之前只认左轴 22 pt 宽的音名列，太难点了；现在格子区域都认。
        // 竖向拖动仍然归外层 DragGesture：SpatialTapGesture 只认「点」。
        //
        // 用 `simultaneousGesture` 而不是 `gesture`：
        // 外层（`VoiceScreen`）挂着一个平移频率轴的 `DragGesture`，
        // `simultaneous` 让两个手势同时成立 ——
        // 不然点音名会把滑动吃掉（或者反过来）。
        .contentShape(Rectangle())
        .simultaneousGesture(
            SpatialTapGesture()
                .onEnded { value in
                    guard let onNoteTap else { return }
                    guard let midi = noteAtAxisY(
                        yPosition: value.location.y,
                        viewHeight: axisHeight,
                        range: range
                    ) else { return }
                    flashHighlight(midi)
                    onNoteTap(midi)
                }
        )
        // 量一下绘图区高度：点左轴时要按 y 换算成音名。
        //
        // 放 `background` 里 —— 它在画布**后面**，不吃触摸。
        .background(
            GeometryReader { geo in
                Color.clear
                    .onAppear { axisHeight = geo.size.height }
                    .onChange(of: geo.size.height) { _, h in axisHeight = h }
            }
        )
        // 页面走了就把淡出定时器停掉，别让它继续改状态。
        .onDisappear { fadeTask?.cancel() }
    }

    /// 让某个音亮一下（像钢琴键被按下再弹起）。
    ///
    /// ## 节奏：先按住，再松开
    ///
    /// 按住 0.8 s（比琴声 0.6 s 还长一点）亮着不动，然后 1.2 s 缓缓淡出，
    /// 总共约 2 s。之前是一上来就淡出、总共 0.7 s —— 用户反馈「一闪就没了」。
    ///
    /// ## 为什么不用 SwiftUI 的动画
    ///
    /// 曲线的 `TimelineView` 每 33 ms 重建一次整层内容
    /// （静态层 + 曲线层都在它的闭包里）。重建时读到的是动画的**目标值**，
    /// 不是动画的中间值 —— 动画会被冲到终点，高亮瞬间消失。
    /// 所以这里用一个定时器按时间推进一个**普通的状态值**：
    /// 每次重建读到的都是真实的当前值。
    private func flashHighlight(_ midi: Int32) {
        highlightedMidi = midi
        highlightOpacity = 1
        fadeTask?.cancel()
        fadeTask = Task { @MainActor in
            let step = 1.0 / 30.0
            var elapsed = 0.0
            while elapsed < Self.litHold + Self.litFade {
                do {
                    try await Task.sleep(nanoseconds: 33_000_000)
                } catch {
                    // 被取消了（点了新的音）—— 直接退出，别再往下写状态。
                    return
                }
                elapsed += step
                // 慢起快收（easeIn）：亮着的时候多亮一会儿，
                // 别一上来就暗下去。
                let t = max(0, (elapsed - Self.litHold) / Self.litFade)
                highlightOpacity = max(0, 1 - t * t)
            }
            highlightOpacity = 0
            if highlightedMidi == midi { highlightedMidi = nil }
        }
    }

    /// 按住的时长（秒）：琴声还在响，键就按着。
    private static let litHold: Double = 0.8

    /// 淡出的时长（秒）：缓缓松开。
    private static let litFade: Double = 1.2


    // MARK: - 曲线本体

    /// 曲线轨迹。
    ///
    /// ## 断线的三条规则（和 Android 版一样）
    ///
    /// 1. **没检出音高**（hz <= 0）—— 连起来会画出「滑到 0 再跳回来」的锯齿；
    /// 2. **清晰度不够**（< 0.3）—— 清音/噪声帧，画出来是一堆毛刺；
    /// 3. **时间上跳了一段**（> 120 ms）—— 中间断了（换气、停唱），
    ///    连起来会画出一条竖线，看着像「从低音直接跳到高音」。
    ///
    /// 第 3 条最容易漏：只按 hz 断的话，两个音之间会连起一条竖线，
    /// 整条曲线看着像一堆竖直的尖峰，而不是一个个音。
    private func drawCurve(context: GraphicsContext, plot: Plot, nowNs: Int64) {
        let points = pointsProvider()
        guard points.count > 1 else { return }

        // 裁剪到绘图区：窗口外的线段直接裁掉 ——
        // 既不会压住左右刻度文字，也不会像「夹紧坐标」那样
        // 在左边缘堆出竖线（真机实测过的那个竖直红线）。
        //
        // `GraphicsContext` 是值类型：`clip` 只作用于这个局部拷贝，
        // 但绘制指令写回的是同一块画布，所以这里裁剪是有效的。
        var context = context
        context.clip(to: Path(CGRect(
            x: plot.left, y: plot.top, width: plot.width, height: plot.height
        )))

        var path = Path()
        var started = false

        // **丢掉过短的有声段**（< 4 帧 ≈ 64 ms）。
        //
        // 真机实测：每句话开头会闪一个 G2（≈100 Hz）——
        // 句首噪声门打开的那几帧里，环境的 100 Hz 嗡声和起音冲击
        // 一起被 YIN 抓成低音，持续 3~4 帧就消失。
        //
        // 跟踪器的起音确认（3 帧）挡不住它，而加长确认帧会破坏
        // 低音滑音（候选计数会被上升的音高重置）。所以在**绘图**这边
        // 事后过滤：整段有声区间只要不足 4 帧，就不画。
        let minRunFrames = 4
        // 预扫一遍：把过短的有声段标记成"无声"（`hz = 0`），
        // 下面的绘制循环遇到它自然就断线了。
        var drawPoints = points
        var scan = 0
        while scan < drawPoints.count {
            let voiced = drawPoints[scan].hz > 0
                && drawPoints[scan].clarity >= voicedClarity
                && drawPoints[scan].rms >= voicedMinRms
            guard voiced else {
                scan += 1
                continue
            }
            var end = scan
            while end < drawPoints.count,
                  drawPoints[end].hz > 0,
                  drawPoints[end].clarity >= voicedClarity,
                  drawPoints[end].rms >= voicedMinRms {
                end += 1
            }
            if end - scan < minRunFrames {
                for k in scan..<end { drawPoints[k] = drawPoints[k].asUnvoiced }
            }
            scan = end
        }

        var lastTimeNs: Int64 = 0
        // 最后一个「画出来的」点的时刻 —— 用来判断曲线是不是「刚画完」。
        //
        // （右边缘填满用的是 `heldHz()` 的中位数，不是最后一点的音高 ——
        //  见下面那段说明。）
        var lastDrawnTimeNs: Int64 = 0

        for point in drawPoints {
            // 横坐标按**这一帧的时刻**算，不是按数据到达的时刻 ——
            // 曲线因此是**匀速**滚动的（每帧走一样的距离），
            // 而不是「数据到一批就跳一下」。
            // **不要夹坐标** —— 夹紧会把窗口外的几个点全压到 `plot.left`，
            // 同一 x 上不同 y 的两个点连起来就是**一条竖线**
            //（真机实测：曲线滚到最左端时出现竖直红线）。
            // 越界交给 Canvas 裁剪（见函数开头的 `context.clip`）。
            let px = plot.left + x(
                timeNs: point.timeNs,
                nowNs: nowNs,
                width: plot.width,
                windowSeconds: windowSeconds
            )
            if point.hz <= 0 || point.clarity < voicedClarity || point.rms < voicedMinRms {
                // 断点：不连线
                started = false
                continue
            }
            // 中间断了（> 120 ms 没数据）→ 也要断。
            if started, (point.timeNs - lastTimeNs) > 120_000_000 {
                started = false
            }
            lastTimeNs = point.timeNs

            let py = y(for: point.hz, height: plot.height, range: range)
            if started {
                path.addLine(to: CGPoint(x: px, y: py))
            } else {
                path.move(to: CGPoint(x: px, y: py))
                started = true
            }
            lastDrawnTimeNs = point.timeNs
        }

        // **把右边缘填满**：把最后几个音的中位数保持到「现在」。
        //
        // ## 为什么
        //
        // iOS 内置麦每次给 4800 帧（100 ms）——
        // 新数据每 102 ms 才来一批。
        // 不填的话，曲线的右端就停在离右边缘 100 ms 的地方，
        // 然后每 102 ms 往前跳 7 px（10 秒窗口的 1%）。
        //
        // ## 为什么取中位数而不是「最后一个点」
        //
        // 单帧的音高有几 Hz 的抖动（YIN 的正常现象），
        // 直接拿最后一个点的 y 去填，右端每来一批数据就上下闪一下 ——
        // 看起来比原来的「跳」还毛糙。
        // 取最近几帧的中位数，右端就稳了；音高真的变了，中位数会跟着变。
        //
        // 只在「最后一次检出很新」时保持（≤ 250 ms）——
        // 停唱之后线就断开，不会拖出一条假尾巴。
        //
        // ## 两个窗口必须一致（这里踩过坑）
        //
        // 之前外层判「≤ 250 ms」、`heldHz` 只看「最近 120 ms」——
        // 当最后一个有声帧落在 120~250 ms 之间时，`heldHz` 返回 **0**，
        // 而 `y(for: 0)` 因为 `hz > 0` 的守卫返回 **0 = 绘图区顶部** →
        // 画出一条从曲线直冲顶部的**竖线**（真机上表现为「最右边一条竖直红线」）。
        let held = started ? heldHz(from: points, nowNs: nowNs) : 0
        let ageNs = nowNs - lastDrawnTimeNs
        if held > 0, ageNs > 0, ageNs <= 120_000_000 {
            path.addLine(
                to: CGPoint(
                    x: plot.right,
                    y: y(for: held, height: plot.height, range: range)
                )
            )
        }

        // 底下垫一层宽而淡的描边，做出发光感（和 Android 版一样）。
        context.stroke(
            path,
            with: .color(palette.trace.opacity(0.18)),
            style: StrokeStyle(lineWidth: 9, lineCap: .round, lineJoin: .round)
        )
        context.stroke(
            path,
            with: .color(palette.trace),
            style: StrokeStyle(lineWidth: 2.6, lineCap: .round, lineJoin: .round)
        )
    }

    /// 右端「保持」用的音高：最近几帧有声帧的**中位数**。
    ///
    /// 单帧音高有几 Hz 的抖动，直接用最后一帧填右端会上下闪；
    /// 中位数稳，音高真变了它也跟得上。
    private func heldHz(from points: [CurvePoint], nowNs: Int64) -> Double {
        var recent: [Double] = []
        recent.reserveCapacity(7)
        for point in points.reversed() {
            // **只看最近 120 ms**。
            //
            // 之前是「往回找 7 个有声帧，不看时间」——
            // 如果最后 200 ms 已经静音了，它会把更早的音高捞出来，
            // 在右边缘拉一条**没有数据支撑的平线**（看起来像"还在唱"）。
            if nowNs - point.timeNs > 120_000_000 { break }
            if point.hz > 0, point.clarity >= voicedClarity, point.rms >= voicedMinRms {
                recent.append(point.hz)
                if recent.count == 7 { break }
            }
        }
        guard !recent.isEmpty else { return 0 }
        return recent.sorted()[recent.count / 2]
    }

    /// 当前音高指示（虚线 + 圆点）。
    private func drawCurrentMarker(context: GraphicsContext, plot: Plot) {
        guard currentHz > 0 else { return }
        let markerY = y(for: currentHz, height: plot.height, range: range)
        guard markerY >= 0, markerY <= plot.height else { return }

        var line = Path()
        line.move(to: CGPoint(x: plot.left, y: markerY))
        line.addLine(to: CGPoint(x: plot.right, y: markerY))
        context.stroke(
            line,
            with: .color(palette.primaryInk.opacity(0.7)),
            style: StrokeStyle(lineWidth: 1.2, dash: [4, 4])
        )

        let dot = CGRect(x: plot.right - 7, y: markerY - 3.5, width: 7, height: 7)
        context.fill(Path(ellipseIn: dot), with: .color(palette.primaryInk))
    }

    /// 回放游标：在冻结的曲线窗口上画一根竖线，表示回放播到哪儿了。
    private func drawReplayCursor(
        context: GraphicsContext,
        plot: Plot,
        progress: Double
    ) {
        let start = min(max(replayCursorStart, 0), 1)
        let p = min(max(progress, 0), 1)
        let t = start + (1 - start) * p
        let cursorX = plot.left + plot.width * CGFloat(t)
        var path = Path()
        path.move(to: CGPoint(x: cursorX, y: plot.top))
        path.addLine(to: CGPoint(x: cursorX, y: plot.top + plot.height))
        context.stroke(
            path,
            with: .color(palette.trace),
            style: StrokeStyle(lineWidth: 1.5)
        )
    }
}

/// 曲线的**静态层**：色带、半音辅助线、音高刻度。
///
/// ## 为什么它单独一个视图、而且是 `Equatable`
///
/// 它要**排文字**（音名、频率、男女声标签）—— 那是最贵的一步。
/// 而曲线数据每 30 帧就更新一次，如果文字跟着重排，纯属白花钱。
///
/// `Equatable` 是关键：SwiftUI 发现输入没变时会**跳过这个视图**，
/// 不重新排文字。
/// （配色变了当然要重排 —— 文字颜色是跟着主题走的。）
///
/// Android 版是同样的两层（`PitchCurve.kt` 的「静态层 / 动态层」）。
struct PitchAxisLayer: View, Equatable {

    /// 当前频率范围（Hz）。
    let range: ClosedRange<Double>

    /// 中性区下界（Hz，含）。
    let bandTransitionStartHz: Double

    /// 女声区下界（Hz，含）。
    let femaleBandStartHz: Double

    /// 背景渐变的可见下界（Hz）。
    let transitionGradientStartHz: Double

    /// 背景渐变的可见上界（Hz）。
    let transitionGradientEndHz: Double

    /// 主色板。
    let palette: VoicePalette

    /// 刚刚点过的音（MIDI 号）—— 给它的标签垫一块底色。
    ///
    /// nil = 没有高亮。
    var highlightedMidi: Int32?

    /// 高亮的不透明度（1 = 刚点亮，0 = 已淡出）。
    let highlightOpacity: Double

    var body: some View {
        Canvas { context, size in
            let plot = plotRect(in: size)
            drawBands(context: context, plot: plot)
            drawHighlight(context: context, plot: plot)
            drawSemitoneGrid(context: context, plot: plot)
            drawAxisLabels(context: context, size: size, plot: plot)
        }
    }

    // MARK: - 各层

    /// 正在响的那个音：整条格子点亮（钢琴键被按下的样子）。
    ///
    /// 画在色带之上、半音网格之下 —— 网格线还看得见，
    /// 高亮像从底下透出来，而不是盖住一切。
    private func drawHighlight(context: GraphicsContext, plot: Plot) {
        guard let midi = highlightedMidi, highlightOpacity > 0.01 else { return }
        let hz = PitchMath.shared.midiToHz(midi: midi)
        guard hz >= range.lowerBound, hz <= range.upperBound else { return }
        let lineY = y(for: hz, height: plot.height, range: range)
        let color = bandColor(for: hz)
        let half: CGFloat = 11

        var context = context
        context.clip(to: Path(CGRect(
            x: plot.left, y: plot.top, width: plot.width, height: plot.height
        )))

        // 上下渐隐：中间亮、两边淡，像被点亮的一条横带。
        let rect = CGRect(
            x: plot.left, y: lineY - half, width: plot.width, height: half * 2
        )
        context.fill(
            Path(rect),
            with: .linearGradient(
                Gradient(colors: [
                    Color.clear,
                    color.opacity(0.42 * highlightOpacity),
                    Color.clear,
                ]),
                startPoint: CGPoint(x: 0, y: rect.minY),
                endPoint: CGPoint(x: 0, y: rect.maxY)
            )
        )

        // 音所在的那条线最亮 —— 一眼看到是哪个半音。
        var line = Path()
        line.move(to: CGPoint(x: plot.left, y: lineY))
        line.addLine(to: CGPoint(x: plot.right, y: lineY))
        context.stroke(
            line,
            with: .color(color.opacity(0.95 * highlightOpacity)),
            lineWidth: 2.5
        )
    }

    /// 男声 / 中性 / 女声参考区 + 音域标签。
    private func drawBands(context: GraphicsContext, plot: Plot) {
        // 背景渐变从 160 Hz 铺到 190 Hz。
        // 先把 y 夹到绘图区里，色带才不会盖到底部留白或坐标栏。
        // （y(for:) 对视野外的频率会返回负数 / 超过 plot.height 的值。）
        let gradientStartY = min(
            max(y(for: transitionGradientStartHz, height: plot.height, range: range), 0),
            plot.height
        )
        let gradientEndY = min(
            max(y(for: transitionGradientEndHz, height: plot.height, range: range), 0),
            plot.height
        )
        guard gradientStartY.isFinite, gradientEndY.isFinite else { return }

        // 色带**只画在绘图区里**。
        var context = context
        context.clip(to: Path(CGRect(
            x: plot.left, y: plot.top, width: plot.width, height: plot.height
        )))

        // 上面是女声区，下面是男声区；蓝 → 粉的渐变从 160 Hz 铺到 190 Hz
        // （比判定边界 165 / 185 各外扩 5 Hz —— 渐变范围更大）。
        var female = Path()
        female.addRect(
            CGRect(
                x: plot.left,
                y: 0,
                width: plot.width,
                height: gradientEndY
            )
        )
        context.fill(female, with: .color(palette.femaleBand))

        var transition = Path()
        transition.addRect(
            CGRect(
                x: plot.left,
                y: gradientEndY,
                width: plot.width,
                height: max(0, gradientStartY - gradientEndY)
            )
        )
        // 中间带：从上端 190 Hz 的粉渐变到下端 160 Hz 的蓝。
        // 色标两端和相邻平色带同色（衔接没有台阶），中段加浓。
        let transitionHeight = gradientStartY - gradientEndY
        if transitionHeight > 0 {
            context.fill(
                transition,
                with: .linearGradient(
                    Gradient(colors: palette.transitionBandStops),
                    startPoint: CGPoint(x: plot.left, y: gradientEndY),
                    endPoint: CGPoint(x: plot.left, y: gradientStartY)
                )
            )
        }

        var male = Path()
        male.addRect(
            CGRect(
                x: plot.left,
                y: gradientStartY,
                width: plot.width,
                height: max(0, plot.height - gradientStartY)
            )
        )
        context.fill(male, with: .color(palette.maleBand))

        // 音域标签固定：女声永远在最上侧，男声永远在最下侧；
        // 不再跟着 165 / 185 的分界跑到中间。「中性」标签已删掉。
        let gap: CGFloat = 4
        let labelHeight: CGFloat = 11
        let topCenter = plot.top + gap + labelHeight / 2
        let bottomCenter = max(topCenter, plot.bottom - gap - labelHeight / 2)

        context.draw(
            Text("女声")
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(palette.trace.opacity(0.9)),
            at: CGPoint(x: plot.left + 8, y: topCenter),
            anchor: .leading
        )
        context.draw(
            Text("男声")
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(palette.primaryInk.opacity(0.9)),
            at: CGPoint(x: plot.left + 8, y: bottomCenter),
            anchor: .leading
        )
    }

    /// 半音辅助线。
    private func drawSemitoneGrid(context: GraphicsContext, plot: Plot) {
        // 每 12 个半音一条主线，中间每 1 个半音一条淡线。
        for midi in midiRange(range) {
            let hz = 440.0 * pow(2.0, (Double(midi) - 69.0) / 12.0)
            guard hz >= range.lowerBound, hz <= range.upperBound else { continue }
            let lineY = y(for: hz, height: plot.height, range: range)
            let isOctave = midi % 12 == 0
            var path = Path()
            path.move(to: CGPoint(x: plot.left, y: lineY))
            path.addLine(to: CGPoint(x: plot.right, y: lineY))
            context.stroke(
                path,
                with: .color(palette.axisLabel.opacity(isOctave ? 0.35 : 0.13)),
                lineWidth: isOctave ? 1 : 0.5
            )
        }
    }

    /// 音高刻度：**左边一列音名，右边一列频率**。
    ///
    /// 和 Android 版一样（见 `PitchCurve.kt`）：
    /// 之前两者都挤在左边一栏里 —— 要么中间留大片空白，要么挤成一团。
    /// 现在左右分栏：两个数各自有稳定的对齐边，
    /// 读起来是一行行「音名 → 频率」。
    ///
    /// 音名与频率都走共享核心（`PitchMath`）—— 和 Android 同一份实现。
    private func drawAxisLabels(context: GraphicsContext, size: CGSize, plot: Plot) {
        // 左轴**只标自然音**（升号全标出来太挤、太丑）。
        // 但整块格子可点 —— 升号的格子也按得到它自己的半音。
        for midi in midiRange(range) where isWholeTone(midi) {
            let hz = PitchMath.shared.midiToHz(midi: Int32(midi))
            guard hz >= range.lowerBound, hz <= range.upperBound else { continue }
            let lineY = y(for: hz, height: plot.height, range: range)
            let isOctave = midi % 12 == 0

            // 刚刚点过的那个音名垫一块底色 ——
            // 让「点了有反应」看得见（Android 版是同一套做法）。
            // 不透明度跟着高亮一起淡出，所以是「亮一下再退下去」。
            //
            // 底色用**这个音所在参考区的颜色**，不用固定的粉 ——
            // 左轴的语义是「男声蓝 / 中性 / 女声粉」，底色写死粉的话，
            // 在男声区点一个音，底色却是粉的，看着像那个音被标错了区。
            if highlightedMidi == Int32(midi), highlightOpacity > 0.01 {
                context.fill(
                    Path(roundedRect: CGRect(x: 0, y: lineY - 8, width: axisLeftWidth, height: 15),
                         cornerRadius: 4),
                    with: .color(bandColor(for: hz).opacity(0.22 * highlightOpacity))
                )
            }

            // 左边：音名（C4、B3…）。八度音名加粗。
            context.draw(
                Text(PitchMath.shared.midiToName(midi: Int32(midi)))
                    .font(.system(size: 10, weight: isOctave ? .bold : .regular))
                    .foregroundStyle(bandColor(for: hz)),
                at: CGPoint(x: 0, y: lineY),
                anchor: .leading
            )

            // 右边：频率（262、247…），右对齐到画布右边缘。
            context.draw(
                Text("\(Int(hz.rounded()))")
                    .font(.system(size: 9))
                    .foregroundStyle(palette.axisLabel),
                at: CGPoint(x: size.width, y: lineY),
                anchor: .trailing
            )
        }
    }

    /// 频率所在的参考区颜色。
    ///
    /// 和曲线上画出来的色带完全一致：165 Hz 以下男声蓝、
    /// 165–185 Hz 中性区粉、185 Hz 及以上女声粉。
    private func bandColor(for hz: Double) -> Color {
        palette.bandColor(
            for: hz,
            transitionBandStartHz: bandTransitionStartHz,
            femaleBandStartHz: femaleBandStartHz
        )
    }
}

// MARK: - 共用的几何换算
//
// 静态层和动态层都要用，所以放在文件级（两个视图都看得到）。

/// 绘图区（曲线真正待的地方）。
///
/// 左右各让出一条**音高刻度**的位置，底部留一条给音域标签。
private struct Plot {
    let left: CGFloat
    let right: CGFloat
    let top: CGFloat
    let bottom: CGFloat

    var width: CGFloat { right - left }
    var height: CGFloat { bottom - top }
}

/// 算出绘图区。
private func plotRect(in size: CGSize) -> Plot {
    let left = axisLeftWidth
    let right = max(left + 1, size.width - axisRightWidth)
    let bottom = max(1, size.height - axisBottomHeight)
    return Plot(left: left, right: right, top: 0, bottom: bottom)
}

/// 时间（秒前）→ x 坐标。
private func x(secondsAgo: Double, width: CGFloat, windowSeconds: Double) -> CGFloat {
    let t = 1.0 - secondsAgo / max(windowSeconds, 0.001)
    return CGFloat(t) * width
}

/// 绝对时刻 → x 坐标。
///
/// `nowNs` 是**这一帧的时刻**（`TimelineView` 给的），
/// 所以曲线的滚动是按屏幕刷新匀速走的，
/// 而不是「数据到一批就跳一格」。
private func x(
    timeNs: Int64,
    nowNs: Int64,
    width: CGFloat,
    windowSeconds: Double
) -> CGFloat {
    let secondsAgo = Double(nowNs - timeNs) / 1_000_000_000.0
    return x(secondsAgo: secondsAgo, width: width, windowSeconds: windowSeconds)
}

#if DEBUG
/// 曲线帧率诊断的计数器（**引用类型** —— `View` 是值类型，
/// 在 `TimelineView` 的闭包里改不了自己的存储属性）。
private final class CurveFrameDiag {
    var count = 0
    var last: Date?
}

/// 全局一份（诊断用，只在主线程读写）。
private let curveFrameDiag = CurveFrameDiag()
#endif
