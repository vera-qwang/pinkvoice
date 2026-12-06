import SwiftUI

/// 音分指针表。
///
/// 中心 0 cent 为「准」，±10 cent 为绿色区（唱准了），越偏越红。
/// 对唱歌来说这是比数字更有用的反馈形式 —— 一眼看出偏高还是偏低。
///
/// ## 和 Android 版对齐
///
/// - 量程 ±50 cent；
/// - 绿色区 ±10 cent，黄色 ±25 cent，再往外是红色；
/// - 没检出音高时**不画指针**（画一个空的轨道）。
struct CentsGauge: View {

    /// 当前偏差（音分）。正 = 偏高。
    let cents: Double

    /// 当前有没有检出音高。
    let voiced: Bool

    /// 色板。
    let palette: VoicePalette

    /// 量程（音分）。
    var rangeCents: Double = 50

    /// 唱准的阈值（音分）。
    var inTuneCents: Double = 10

    /// 「接近」的阈值（音分）。
    var nearTuneCents: Double = 25

    var body: some View {
        Canvas { context, size in
            let axisY = size.height * 0.42
            let halfRange = size.width / 2

            // 轨道
            let track = Path(roundedRect: CGRect(x: 0, y: axisY - 3, width: size.width, height: 6),
                             cornerRadius: 3)
            context.fill(track, with: .color(palette.axisLabel.opacity(0.18)))

            // 唱准区 ±10 cent
            let inTuneWidth = inTuneCents / rangeCents * halfRange
            let zone = Path(
                roundedRect: CGRect(
                    x: halfRange - inTuneWidth,
                    y: axisY - 3,
                    width: inTuneWidth * 2,
                    height: 6
                ),
                cornerRadius: 3
            )
            context.fill(zone, with: .color(palette.inTune.opacity(0.5)))

            // 中心刻度
            var tick = Path()
            tick.move(to: CGPoint(x: halfRange, y: axisY - 9))
            tick.addLine(to: CGPoint(x: halfRange, y: axisY + 9))
            context.stroke(tick, with: .color(palette.axisLabel), lineWidth: 1.5)

            // 指针
            if voiced {
                let clamped = max(-rangeCents, min(rangeCents, cents))
                let px = halfRange + clamped / rangeCents * halfRange
                let color: Color
                if abs(cents) <= inTuneCents {
                    color = palette.inTune
                } else if abs(cents) <= nearTuneCents {
                    color = palette.nearTune
                } else {
                    color = palette.offTune
                }
                var needle = Path()
                needle.move(to: CGPoint(x: px, y: axisY - 16))
                needle.addLine(to: CGPoint(x: px, y: axisY + 16))
                context.stroke(needle, with: .color(color.opacity(0.35)), lineWidth: 7)
                context.fill(
                    Path(ellipseIn: CGRect(x: px - 7, y: axisY - 7, width: 14, height: 14)),
                    with: .color(color)
                )
                context.fill(
                    Path(ellipseIn: CGRect(x: px - 2.6, y: axisY - 2.6, width: 5.2, height: 5.2)),
                    with: .color(palette.needleInner)
                )
            }

            // 刻度文字
            drawText("-50", at: CGPoint(x: 0, y: axisY + 13), in: &context, size: size)
            drawText("0", at: CGPoint(x: halfRange - 4, y: axisY + 13), in: &context, size: size)
            drawText("+50", at: CGPoint(x: size.width - 22, y: axisY + 13), in: &context, size: size)
        }
        // 高度比 Android 的 34 大一截。
        //
        // Android 那边刻度文字画在 `axisY + 13` 处，画布只给 34 ——
        // 文字其实**溢出画布**了，但 Compose 允许画到界外。
        // SwiftUI 的 `Canvas` 会**裁剪**，同样的数字就会把 "-50/+50" 切掉一半。
        //
        // 所以这里给足 44：axisY = 18.5，+13 = 31.5，再加约 12 的字高 ≈ 43.5。
        .frame(height: 44)
    }

    /// 画刻度文字。
    private func drawText(
        _ text: String,
        at point: CGPoint,
        in context: inout GraphicsContext,
        size: CGSize
    ) {
        // 注意用 `foregroundColor` 而不是 `foregroundStyle` ——
        // 只有前者返回 `Text` 本身（后者返回 `some View`），
        // 而 `GraphicsContext.draw` 要的是 `Text`。
        context.draw(
            Text(text)
                .font(.system(size: 10))
                .foregroundColor(palette.axisLabel),
            at: point,
            anchor: .topLeading
        )
    }
}

/// 竖直电平表：麦克风输入强度。
///
/// 和 Android 版一样用**峰值**而不是平均值 ——
/// 练声时要能看见「刚才那一下是不是太大」。
struct LevelMeter: View {

    /// 归一化后的强度（0..1）。
    let level: Double

    /// 有没有检出音高（没检出时电平表变灰 —— 说明是没在唱，不是没声音）。
    let voiced: Bool

    /// 色板。
    let palette: VoicePalette

    var body: some View {
        Canvas { context, size in
            let w = size.width
            let h = size.height

            // 底槽
            let groove = Path(
                roundedRect: CGRect(x: 0, y: 0, width: w, height: h),
                cornerRadius: w / 2
            )
            context.fill(groove, with: .color(palette.axisLabel.opacity(0.15)))

            // 填充
            let filled = max(0, min(1, level)) * h
            if filled > 1 {
                let bar = Path(
                    roundedRect: CGRect(x: 0, y: h - filled, width: w, height: filled),
                    cornerRadius: w / 2
                )
                let color = voiced ? palette.primaryInk : palette.axisLabel.opacity(0.5)
                context.fill(bar, with: .color(color))
            }
        }
        .frame(width: 6)
    }
}

/// 读数卡片：一行标题 + 一行大数字 + 若干副读数。
struct ReadoutCard<Content: View>: View {

    /// 标题。
    let title: String

    /// 主读数（大的那个）。
    let value: String

    /// 主读数下面的小字（没有就省略）。
    let subtitle: String?

    /// 副读数区域。
    @ViewBuilder var extras: () -> Content

    /// 色板。
    let palette: VoicePalette

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title)
                .font(.system(size: 13))
                .foregroundStyle(palette.axisLabel)

            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(value)
                    .font(.system(size: 34, weight: .semibold, design: .rounded))
                    .foregroundStyle(palette.primaryText)
                    // 数字滚动动画（iOS 16+）。
                    //
                    // 用 `#if os(iOS)` 包起来有两个理由：
                    // 1. 这个 API macOS 12 没有 —— 而本地类型检查用的是 macOS SDK，
                    //    不包起来就**整个模块编译不过**，后面的文件都查不到；
                    // 2. `#if` 的假分支**不做类型检查** —— 所以这段在 iOS 上
                    //    仍然是会被检查的（CI 的 xcodebuild build 会验）。
                    #if os(iOS)
                    .contentTransition(.numericText())
                    #endif

                if let subtitle {
                    Text(subtitle)
                        .font(.system(size: 14))
                        .foregroundStyle(palette.axisLabel)
                }
            }

            extras()
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
