import Foundation

/// 音高轴上的**纯数学**：频率 ↔ MIDI ↔ 屏幕 y，
/// 以及「左轴上某个位置对应哪个音名」。
///
/// ## 为什么单独一个文件
///
/// 它**不依赖任何东西** —— 连共享核心都不用（公式就写在下面）。
///
/// 于是它能被编进测试 target 直接测（见 `project.yml` 的 `PinkVoiceTests`），
/// 不用把整个 `PitchCurveView.swift`（它拖着 SwiftUI、配色、音频引擎）
/// 拖进测试 target。
///
/// ## 和 Android 版是同一套判据
///
/// Android 那边是 `PitchCurve.kt` 的 `noteAtAxisY`。
/// 两端必须一致 —— 不然同一个位置在两个手机上会点出不同的音。

// MARK: - 坐标栏的尺寸

/// 左侧音名列的宽度（pt）。
///
/// 和 Android 的 `LEFT_AXIS_DP = 22` 对齐。
let axisLeftWidth: CGFloat = 22

/// 右侧频率列的宽度（pt）。
///
/// 和 Android 的 `RIGHT_AXIS_DP = 26` 对齐。
let axisRightWidth: CGFloat = 26

/// 底部给「女声 / 男声」标签留的位置（pt）。
///
/// 最低音的标签会往下探出绘图区一点，不留这一条会被裁掉半截
/// （Android 那边是 `BOTTOM_LABEL_DP = 12`）。
/// 10 pt 的标签行盒一半才 6 pt，8 pt 够用；12 会在底部多出一截
/// 没有内容的留白（真机反馈「下边留白太大」）。
let axisBottomHeight: CGFloat = 8

// MARK: - MIDI 与频率

/// 自然音的半音偏移（C D E F G A B）。
let naturalPitchClasses: Set<Int> = [0, 2, 4, 5, 7, 9, 11]

/// 是自然音（始终显示音名的那些；升号在空间够时也显示）。
func isWholeTone(_ midi: Int) -> Bool {
    let pitchClass = ((midi % 12) + 12) % 12
    return naturalPitchClasses.contains(pitchClass)
}

/// 频率 → MIDI 音符号（A4 = 69 = 440 Hz）。
///
/// `69 + 12·log₂(f/440)`。
///
/// **之前这里写错过**：写成了 `12·(log₂(f) + 3)`，那是把
/// 「12 平均律的对数」和「MIDI 编号」混在了一起 ——
/// 算出来 80 Hz 是 MIDI 111（实际是 39），
/// 于是每条辅助线都被 `hz >= lowerBound` 过滤掉，**一条都不画**。
func midiOf(_ hz: Double) -> Double {
    69.0 + 12.0 * log2(hz / 440.0)
}

/// 落在频率范围内的所有半音的 MIDI 号。
func midiRange(_ range: ClosedRange<Double>) -> ClosedRange<Int> {
    let lo = Int(midiOf(range.lowerBound).rounded(.up))
    let hi = Int(midiOf(range.upperBound).rounded(.down))
    return lo...max(lo, hi)
}

// MARK: - 坐标

/// 频率 → y 坐标（0 是顶，1 是底）。
func y(for hz: Double, height: CGFloat, range: ClosedRange<Double>) -> CGFloat {
    let lo = log(range.lowerBound)
    let hi = log(range.upperBound)
    guard hi > lo, hz > 0 else { return 0 }
    let t = (log(hz) - lo) / (hi - lo)
    return CGFloat(1.0 - t) * height
}

/// 绘图区里某个 y 坐标对应哪个音名（整块格子区域可点，不只左轴）。
///
/// 取**最近的那个半音** —— 标签之间有缝，点缝里也给出个答案，
/// 比「点不中，什么都没发生」好用。
///
/// - Parameters:
///   - yPosition: 点击位置（相对绘图区顶边，pt）。
///   - viewHeight: 绘图区（整个曲线视图）的高度，pt。
///   - range: 当前可见的频率范围。
/// - Returns: MIDI 号；不在音域里时返回 nil。
func noteAtAxisY(
    yPosition: CGFloat,
    viewHeight: CGFloat,
    range: ClosedRange<Double>
) -> Int32? {
    guard viewHeight > 0 else { return nil }
    let plotHeight = max(1, viewHeight - axisBottomHeight)
    var best: Int32?
    var bestDistance = CGFloat.greatestFiniteMagnitude
    for midi in midiRange(range) {
        let hz = 440.0 * pow(2.0, (Double(midi) - 69.0) / 12.0)
        guard hz >= range.lowerBound, hz <= range.upperBound else { continue }
        let distance = abs(y(for: hz, height: plotHeight, range: range) - yPosition)
        if distance < bestDistance {
            bestDistance = distance
            best = Int32(midi)
        }
    }
    return best
}
