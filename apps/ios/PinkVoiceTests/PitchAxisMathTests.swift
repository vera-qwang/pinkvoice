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
        for midi in [43, 45, 48, 52, 57, 60, 62] {
            XCTAssertEqual(
                noteAtAxisY(yPosition: yOf(midi), viewHeight: plotHeight, range: range),
                Int32(midi),
                "点音名应该得到它自己"
            )
        }
    }

    /// 只有**自然音**有标签，也只有它们能点。
    func testOnlyNaturalNotesAreTappable() {
        // 升号的半音没有标签 —— 点在它自己的位置上，
        // 应该落到最近的那个自然音，而不是报一个没有采样的键。
        let got = noteAtAxisY(yPosition: yOf(49), viewHeight: plotHeight, range: range)
        XCTAssertNotNil(got, "点 C#3 应该落到某个自然音上")
        if let got {
            XCTAssertTrue(
                naturalPitchClasses.contains(Int(got) % 12),
                "不该点到升号上：\(got)"
            )
        }
    }

    /// 点在两个音名之间的缝里 → 给出**最近**的那个，不是什么都不发生。
    func testTappingBetweenLabelsGivesNearestNote() {
        let g3 = 55
        let a3 = 57
        let middle = (yOf(g3) + yOf(a3)) / 2
        let got = noteAtAxisY(yPosition: middle, viewHeight: plotHeight, range: range)
        XCTAssertTrue(
            got == Int32(g3) || got == Int32(a3),
            "缝里应该给出 G3 或 A3，实际 \(String(describing: got))"
        )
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
        for midi in 28...84 {
            let got = noteAtAxisY(
                yPosition: yOf(midi),
                viewHeight: plotHeight,
                range: 40...1000
            )
            if let got {
                XCTAssertTrue(
                    (28...84).contains(Int(got)),
                    "MIDI \(got) 不在钢琴的音域里"
                )
            }
        }
    }
}
