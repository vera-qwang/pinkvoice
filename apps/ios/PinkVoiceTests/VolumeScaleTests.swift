import XCTest

/// 音量刻度换算（[VolumeScale]）的回归测试。
///
/// ## 为什么这些锚点是硬约定
///
/// 界面刻度和底下增益的对应关系是**产品决定**，不是数学推出来的：
///
/// | 界面 | 增益 |
/// |---|---|
/// | 0% | 1.0×（硬件音量拉满） |
/// | 50% | 1.5×（默认） |
/// | 100% | 4.0×（上限） |
///
/// 换句话说：**默认正好落在滑块中间**，而且常用的那一段（前半）更细腻。
/// 改这些数会同时改掉默认音量和滑块的手感，所以用测试钉住。
final class VolumeScaleTests: XCTestCase {

    /// 三个锚点。
    func testAnchors() {
        XCTAssertEqual(VolumeScale.gain(forDisplay: 0), 1.0, accuracy: 1e-9,
                       "0% 应该是硬件音量拉满（增益 1.0）")
        XCTAssertEqual(VolumeScale.gain(forDisplay: 50), 1.5, accuracy: 1e-9,
                       "50% 应该是默认（增益 1.5）")
        XCTAssertEqual(VolumeScale.gain(forDisplay: 100), 4.0, accuracy: 1e-9,
                       "100% 应该是上限（增益 4.0）")
    }

    /// 反过来也一样。
    func testAnchorsInverted() {
        XCTAssertEqual(VolumeScale.display(forGain: 1.0), 0, accuracy: 1e-9)
        XCTAssertEqual(VolumeScale.display(forGain: 1.5), 50, accuracy: 1e-9)
        XCTAssertEqual(VolumeScale.display(forGain: 4.0), 100, accuracy: 1e-9)
    }

    /// 默认增益显示成 50%（不是 17%）。
    func testDefaultIsHalfway() {
        XCTAssertEqual(
            VolumeScale.display(forGain: VolumeScale.defaultGain),
            50,
            accuracy: 1e-9,
            "默认音量应该正好在滑块中间"
        )
    }

    /// 刻度 → 增益 → 刻度，来回要稳。
    ///
    /// 滑块每动一格都要走这条路；不稳的话滑块会「跳」。
    func testRoundTripIsStable() {
        for display in stride(from: 0.0, through: 100.0, by: 1.0) {
            let gain = VolumeScale.gain(forDisplay: display)
            let back = VolumeScale.display(forGain: gain)
            XCTAssertEqual(back, display, accuracy: 1e-6,
                           "刻度 \(display) 往返之后不该变")
        }
    }

    /// 超界要夹住，不能算出越界的增益。
    func testOutOfRangeIsClamped() {
        XCTAssertEqual(VolumeScale.gain(forDisplay: -50), 1.0, accuracy: 1e-9)
        XCTAssertEqual(VolumeScale.gain(forDisplay: 500), 4.0, accuracy: 1e-9)
        XCTAssertEqual(VolumeScale.display(forGain: 0), 0, accuracy: 1e-9)
        XCTAssertEqual(VolumeScale.display(forGain: 99), 100, accuracy: 1e-9)
    }

    /// 刻度越大增益越大（不能反过来）。
    func testMonotonic() {
        var last = VolumeScale.gain(forDisplay: 0)
        for display in stride(from: 1.0, through: 100.0, by: 1.0) {
            let gain = VolumeScale.gain(forDisplay: display)
            XCTAssertGreaterThan(gain, last, "刻度 \(display) 的增益必须更大")
            last = gain
        }
    }

    /// 前半段比后半段**细腻**（这正是要锚点式而不是线性的原因）。
    func testLowerHalfIsFiner() {
        // 前半：每 1% 刻度 = 0.01 倍增益
        XCTAssertEqual(
            VolumeScale.gain(forDisplay: 1) - VolumeScale.gain(forDisplay: 0),
            0.01,
            accuracy: 1e-9
        )
        // 后半：每 1% 刻度 = 0.05 倍增益
        XCTAssertEqual(
            VolumeScale.gain(forDisplay: 51) - VolumeScale.gain(forDisplay: 50),
            0.05,
            accuracy: 1e-9
        )
    }
}
