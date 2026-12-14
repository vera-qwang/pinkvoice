import Foundation
import XCTest

/// 设置持久化（`Prefs`）的回归测试。
///
/// ## 这些测试测什么
///
/// **存进去的能读回来**，以及**存坏的值不会把 App 带崩**。
///
/// 第二条比第一条重要：持久化的值可能来自旧版本、
/// 备份恢复、甚至被人在调试器里手改过。
/// 而 `rangeMin = 0` 会让 `midiOf(0) = -∞` → `Int(-∞)` 运行时 trap ——
/// 所以**读端必须校验**，这条守的就是它。
///
/// ## 为什么用独立的 suite
///
/// 测试跑在 App 的进程里，`UserDefaults.standard` 就是**真的**那一份 ——
/// 在这里写会污染真实用户的设置（模拟器上无所谓，但习惯不好）。
/// 所以每个用例用一套自己的 suite，测完拆掉。
final class PrefsTests: XCTestCase {

    /// 测试用的 suite 名。
    private let suiteName = "com.vera.pinkvoice.tests.prefs"

    /// 测试用的 `UserDefaults`。
    private var defaults: UserDefaults!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: suiteName)
        // suite 可能是上一次跑剩的 —— 每次都从干净状态开始。
        defaults.removePersistentDomain(forName: suiteName)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        defaults = nil
        super.tearDown()
    }

    // MARK: 返听音量

    /// 音量能存能取（**这是这次补的那一项**）。
    ///
    /// 以前 `monitorVolume` 的 `didSet` 只推给播放器，没写盘 ——
    /// 用户调完滑块、杀掉 App 再开，音量又回到 150%。
    func testMonitorVolumeRoundTrip() {
        Prefs.setMonitorVolume(2.5, in: defaults)
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            2.5,
            "写进去的音量应该原样读回来"
        )
    }

    /// 没存过就用默认值。
    func testMonitorVolumeFallsBackWhenMissing() {
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            1.5,
            "没存过就该用默认值"
        )
    }

    /// 越界的值读的时候退回默认（不能带进业务逻辑）。
    ///
    /// 400% 是 `VoiceProcessingChain.maxGain` 的上限，再高就削顶了。
    func testMonitorVolumeRejectsOutOfRange() {
        defaults.set(9.0, forKey: Prefs.Key.monitorVolume)
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            1.5,
            "越界的音量应该退回默认，而不是被夹成 4"
        )
    }

    /// `NaN` 不能读成音量。
    func testMonitorVolumeRejectsNaN() {
        defaults.set(Double.nan, forKey: Prefs.Key.monitorVolume)
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            1.5,
            "NaN 不是音量，应该退回默认"
        )
    }

    /// 写的时候越界就夹回去（不让坏值进盘）。
    ///
    /// 下限是 **1**（界面刻度 0% = 硬件音量拉满，不再有「静音」那一档 ——
    /// 静音靠系统音量）。
    func testMonitorVolumeClampsOnWrite() {
        Prefs.setMonitorVolume(9, in: defaults)
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            4,
            "写的时候应该夹到上限 4（= maxGain）"
        )
        Prefs.setMonitorVolume(-1, in: defaults)
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            1,
            "写的时候应该夹到下限 1（= 硬件音量拉满）"
        )
    }

    /// `NaN` 不写盘（宁可这次不生效，也不能写进去）。
    func testMonitorVolumeIgnoresNaNOnWrite() {
        Prefs.setMonitorVolume(2, in: defaults)
        Prefs.setMonitorVolume(.nan, in: defaults)
        XCTAssertEqual(
            Prefs.monitorVolume(default: 1.5, in: defaults),
            2,
            "NaN 不该覆盖掉已经存好的音量"
        )
    }

    // MARK: 回放窗口

    /// 窗口秒数能存能取。
    func testWindowSecondsRoundTrip() {
        Prefs.setWindowSeconds(30, in: defaults)
        XCTAssertEqual(
            Prefs.windowSeconds(default: 10, in: defaults),
            30,
            "选过的回放窗口不该每次开 App 都退回默认"
        )
    }

    /// 越界的窗口退回默认（和 Android 的 `Prefs.replayWindowSeconds` 一样）。
    func testWindowSecondsRejectsOutOfRange() {
        defaults.set(0, forKey: Prefs.Key.windowSeconds)
        XCTAssertEqual(Prefs.windowSeconds(default: 10, in: defaults), 10)
        defaults.set(100000, forKey: Prefs.Key.windowSeconds)
        XCTAssertEqual(Prefs.windowSeconds(default: 10, in: defaults), 10)
    }

    /// 存的是别的类型（写坏成字符串）也不能当成窗口。
    func testWindowSecondsRejectsWrongType() {
        defaults.set("20", forKey: Prefs.Key.windowSeconds)
        XCTAssertEqual(
            Prefs.windowSeconds(default: 10, in: defaults),
            10,
            "类型不对就该退回默认"
        )
    }

    // MARK: 外观

    /// 外观能存能取。
    func testThemeRawRoundTrip() {
        Prefs.setThemeRaw("dark", in: defaults)
        XCTAssertEqual(Prefs.themeRaw(in: defaults), "dark")
    }

    // MARK: 频率范围

    /// 倒过来的范围（400–100）读出来必须被修好。
    ///
    /// 滑块能拖成「400–100」并持久化 ——
    /// 不修的话界面显示 400–100、曲线却按 100–400 画。
    func testFrequencyRangeFixesInvertedRange() {
        defaults.set(400.0, forKey: Prefs.Key.rangeMin)
        defaults.set(100.0, forKey: Prefs.Key.rangeMax)
        let r = Prefs.frequencyRange(defaultMin: 80, defaultMax: 270, in: defaults)
        XCTAssertLessThan(r.min, r.max, "下限必须小于上限")
        XCTAssertGreaterThanOrEqual(
            r.max - r.min,
            Prefs.minRangeSpanHz,
            "跨度不能小于 \(Prefs.minRangeSpanHz) Hz"
        )
    }

    /// `NaN` 的范围退回默认（`midiOf(0) = -∞` 会直接崩）。
    func testFrequencyRangeFallsBackOnNonFinite() {
        defaults.set(Double.nan, forKey: Prefs.Key.rangeMin)
        defaults.set(Double.infinity, forKey: Prefs.Key.rangeMax)
        let r = Prefs.frequencyRange(defaultMin: 80, defaultMax: 270, in: defaults)
        XCTAssertTrue(r.min.isFinite)
        XCTAssertTrue(r.max.isFinite)
        XCTAssertEqual(r.min, 80)
        XCTAssertEqual(r.max, 270)
    }

    /// 修好的值要**写回去**（别每次启动都带着坏值跑一遍）。
    func testFrequencyRangeWritesSanitizedValuesBack() {
        defaults.set(400.0, forKey: Prefs.Key.rangeMin)
        defaults.set(100.0, forKey: Prefs.Key.rangeMax)
        let r = Prefs.frequencyRange(defaultMin: 80, defaultMax: 270, in: defaults)
        XCTAssertEqual(
            defaults.double(forKey: Prefs.Key.rangeMin),
            r.min,
            "修好的下限要写回盘上"
        )
        XCTAssertEqual(
            defaults.double(forKey: Prefs.Key.rangeMax),
            r.max,
            "修好的上限要写回盘上"
        )
    }

    /// 写的时候越界就夹回去。
    func testRangeWritesAreClamped() {
        Prefs.setRangeMin(0, in: defaults)
        XCTAssertEqual(defaults.double(forKey: Prefs.Key.rangeMin), Prefs.minRangeHz)
        Prefs.setRangeMax(5000, in: defaults)
        XCTAssertEqual(defaults.double(forKey: Prefs.Key.rangeMax), Prefs.maxRangeHz)
    }

    /// 正常的范围读出来还是原样（别被「修」掉了）。
    func testFrequencyRangeKeepsValidValues() {
        defaults.set(120.0, forKey: Prefs.Key.rangeMin)
        defaults.set(320.0, forKey: Prefs.Key.rangeMax)
        let r = Prefs.frequencyRange(defaultMin: 80, defaultMax: 270, in: defaults)
        XCTAssertEqual(r.min, 120)
        XCTAssertEqual(r.max, 320)
    }
}
