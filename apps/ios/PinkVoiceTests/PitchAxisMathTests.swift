import XCTest

/// 左轴音名的点选逻辑（`PitchAxisMath.swift`）的回归测试。
///
/// ## 为什么两端都要有这份测试
///
/// Android 那边有一份一模一样的（`PitchCurveAxisTest.kt`）。
///
/// 点左边的音名会弹钢琴参考音 —— 如果「点的位置」和「画的位置」对不上，
/// 用户点 C4 却听到 D4，**比不响还糟**：他以为自己唱的是 C4，
/// 实际在对着 D4 唱。
///
/// 所以两端必须用同一套判据，且都要有测试盯着。
final class PitchAxisMathTests: XCTestCase {

    /// 绘图区高度（pt）。和真机上的量级差不多。
    private let plotHeight: CGFloat = 600

    /// 默认视野：90–300 Hz。
    private let range: ClosedRange<Double> = 90...300

    /// 某个音名在左轴上的 y（和画的时候用同一个公式）。
    private func yOf(_ midi: Int) -> CGFloat {
        let hz = 440.0 * pow(2.0, (Double(midi) - 69.0) / 12.0)
        return y(for: hz, height: plotHeight - axisBottomHeight, range: range)
    }

    /// 点在音名的**正中间** → 就是那个音。
    func testTappingLabelGivesThatNote() {
        for midi in [43, 45, 48, 49, 52, 54, 57, 60, 61, 62] {
            XCTAssertEqual(
                noteAtAxisY(yPosition: yOf(midi), viewHeight: plotHeight, range: range),
                Int32(midi),
                "点音名应该得到它自己"
            )
        }
    }

    /// 升号（比如 F#3）现在也能点，而且点的就是它自己。
    func testSharpNotesAreTappable() {
        for midi in [49, 54, 61] { // C#3, F#3, C#4
            XCTAssertEqual(
                noteAtAxisY(yPosition: yOf(midi), viewHeight: plotHeight, range: range),
                Int32(midi),
                "升号 \(midi) 应该能点出来"
            )
        }
    }

    /// 点在两个半音之间的缝里 → 给出**最近**的那个，不是什么都不发生。
    func testTappingBetweenLabelsGivesNearestNote() {
        let g3 = 55
        let a3 = 57
        let middle = (yOf(g3) + yOf(a3)) / 2
        let got = noteAtAxisY(yPosition: middle, viewHeight: plotHeight, range: range)
        XCTAssertEqual(got, 56, "G3 和 A3 中间就是 G#3")
    }

    /// 视野里一个音名都没有时 → nil（不响）。
    func testEmptyRangeGivesNothing() {
        let got = noteAtAxisY(yPosition: 10, viewHeight: plotHeight, range: 200...205)
        XCTAssertNil(got, "没有音名就不该有声音")
    }

    /// 高度没量出来时也不能乱点。
    func testZeroHeightGivesNothing() {
        XCTAssertNil(
            noteAtAxisY(yPosition: 100, viewHeight: 0, range: range),
            "没量到高度就不该有声音"
        )
    }

    /// 点出来的音一定要在钢琴的音域里 —— 否则点了没声音。
    ///
    /// 轴最低能滑到 40 Hz（E1），所以下限取 E1（MIDI 28）。
    func testEveryTappableNoteIsInsideThePianoRange() {
        for midi in 28...83 { // 40–1000 Hz 里能显示的 E1–B5
            let hz = 440.0 * pow(2.0, (Double(midi) - 69.0) / 12.0)
            let yPosition = y(
                for: hz,
                height: plotHeight - axisBottomHeight,
                range: 40...1000
            )
            let got = noteAtAxisY(
                yPosition: yPosition,
                viewHeight: plotHeight,
                range: 40...1000
            )
            XCTAssertEqual(got, Int32(midi), "这个半音应该能点出来")
            XCTAssertTrue((28...84).contains(Int(got ?? -1)), "不在钢琴的音域里")
        }
    }
}
