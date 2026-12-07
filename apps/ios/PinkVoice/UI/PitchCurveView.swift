import SwiftUI

/// 曲线上的一点。
struct CurvePoint {
    /// 频率（Hz）。0 = 这一帧没检出音高（画成断开的点）。
    let hz: Double
    /// 相对时间（秒）—— 0 是窗口的**右端**（现在）。
    let secondsAgo: Double
}

/// 音高曲线。
///
/// ## 和 Android 版对齐的几件事
///
/// 1. **频率轴是对数的** —— 人耳对音高是等比感知的。
///    横轴是时间，纵轴是频率（半音格）。
/// 2. **男女声区以 E3（164.81 Hz）分界** —— 下面是蓝色（男声区），
///    上面是粉色（女声区）。**E3 本身归粉色区**（女声区优先判定）。
/// 3. **半音辅助线** —— 每 12 个半音一条主线，中间每 1 个半音一条淡线。
/// 4. **视野可以滑动和缩放** —— 上下滑动平移、双指捏合缩放。
///
/// ## 为什么曲线会断
///
/// 没检出音高的帧**不连线** —— 连起来会画出「滑到 0 再跳回来」的锯齿，
/// 看起来像程序坏了。Android 版也是这么画的。
struct PitchCurveView: View {

    /// 曲线数据。
    let points: [CurvePoint]

    /// 显示窗口（秒）。
    let windowSeconds: Double

    /// 当前频率范围（Hz）。
    let range: ClosedRange<Double>

    /// 当前音高（Hz）。0 = 没检出。
    let currentHz: Double

    /// 男女声分界线（Hz，= E3）。由模型从共享核心的 `VoiceBands` 取来。
    ///
    /// 不在这个文件里写死 —— 之前这里有个 `164.81` 字面量，
    /// 而核心里有 `VoiceBands.BOUNDARY_HZ`，两个数字各改各的迟早对不上。
    let bandBoundaryHz: Double

    /// 主色板。
    let palette: VoicePalette



    var body: some View {
        Canvas { context, size in
            drawBands(context: context, size: size)
            drawSemitoneGrid(context: context, size: size)
            drawCurve(context: context, size: size)
            drawCurrentMarker(context: context, size: size)
        }
    }

    // MARK: - 坐标换算

    /// 频率 → y 坐标（0 是顶，1 是底）。
    private func y(for hz: Double, height: CGFloat) -> CGFloat {
        let lo = log(range.lowerBound)
        let hi = log(range.upperBound)
        guard hi > lo, hz > 0 else { return 0 }
        let t = (log(hz) - lo) / (hi - lo)
        return CGFloat(1.0 - t) * height
    }

    /// 时间（秒前）→ x 坐标。
    private func x(secondsAgo: Double, width: CGFloat) -> CGFloat {
        let t = 1.0 - secondsAgo / max(windowSeconds, 0.001)
        return CGFloat(t) * width
    }

    // MARK: - 各层

    /// 男女声参考区。
    private func drawBands(context: GraphicsContext, size: CGSize) {
        let boundaryY = y(for: bandBoundaryHz, height: size.height)
        guard boundaryY.isFinite else { return }

        // 下面（y > boundaryY）是男声区，上面是女声区。
        var male = Path()
        male.addRect(
            CGRect(
                x: 0,
                y: boundaryY,
                width: size.width,
                height: max(0, size.height - boundaryY)
            )
        )
        context.fill(male, with: .color(palette.maleBand))

        var female = Path()
        female.addRect(
            CGRect(
                x: 0,
                y: 0,
                width: size.width,
                height: max(0, boundaryY)
            )
        )
        context.fill(female, with: .color(palette.femaleBand))
    }

    /// 频率 → MIDI 音符号（A4 = 69 = 440 Hz）。
    ///
    /// `69 + 12·log₂(f/440)`。
    ///
    /// **之前这里写错过**：写成了 `12·(log₂(f) + 3)`，那是把
    /// 「12 平均律的对数」和「MIDI 编号」混在了一起 ——
    /// 算出来 80 Hz 是 MIDI 111（实际是 39），
    /// 于是每条辅助线都被 `hz >= lowerBound` 过滤掉，**一条都不画**。
    private func midiOf(_ hz: Double) -> Double {
        69.0 + 12.0 * log2(hz / 440.0)
    }

    /// 半音辅助线。
    private func drawSemitoneGrid(context: GraphicsContext, size: CGSize) {
        // 每 12 个半音一条主线，中间每 1 个半音一条淡线。
        let minMidi = Int(midiOf(range.lowerBound).rounded(.down))
        let maxMidi = Int(midiOf(range.upperBound).rounded(.up))

        for midi in minMidi...maxMidi {
            let hz = 440.0 * pow(2.0, (Double(midi) - 69.0) / 12.0)
            guard hz >= range.lowerBound, hz <= range.upperBound else { continue }
            let lineY = y(for: hz, height: size.height)
            let isOctave = midi % 12 == 0
            var path = Path()
            path.move(to: CGPoint(x: 0, y: lineY))
            path.addLine(to: CGPoint(x: size.width, y: lineY))
            context.stroke(
                path,
                with: .color(palette.axisLabel.opacity(isOctave ? 0.35 : 0.13)),
                lineWidth: isOctave ? 1 : 0.5
            )
        }
    }

    /// 曲线轨迹。
    private func drawCurve(context: GraphicsContext, size: CGSize) {
        guard points.count > 1 else { return }

        var path = Path()
        var started = false

        for point in points {
            let px = x(secondsAgo: point.secondsAgo, width: size.width)
            if point.hz <= 0 {
                // 断点：不连线
                started = false
                continue
            }
            let py = y(for: point.hz, height: size.height)
            if started {
                path.addLine(to: CGPoint(x: px, y: py))
            } else {
                path.move(to: CGPoint(x: px, y: py))
                started = true
            }
        }

        context.stroke(
            path,
            with: .color(palette.trace),
            style: StrokeStyle(lineWidth: 2.6, lineCap: .round, lineJoin: .round)
        )
    }

    /// 当前音高指示（虚线 + 圆点）。
    private func drawCurrentMarker(context: GraphicsContext, size: CGSize) {
        guard currentHz > 0 else { return }
        let markerY = y(for: currentHz, height: size.height)
        guard markerY >= 0, markerY <= size.height else { return }

        var line = Path()
        line.move(to: CGPoint(x: 0, y: markerY))
        line.addLine(to: CGPoint(x: size.width, y: markerY))
        context.stroke(
            line,
            with: .color(palette.primaryInk.opacity(0.7)),
            style: StrokeStyle(lineWidth: 1.2, dash: [4, 4])
        )

        let dot = CGRect(x: size.width - 7, y: markerY - 3.5, width: 7, height: 7)
        context.fill(Path(ellipseIn: dot), with: .color(palette.primaryInk))
    }
}
