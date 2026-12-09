import XCTest
import PinkVoiceCore

/// 共享核心在 iOS 侧的冒烟测试。
///
/// ## 这些测试测什么
///
/// 主要是**互操作层**（`PitchAnalyzerBridge`）——
/// 它是 Kotlin 那边暴露给 Swift 的门面，参数顺序、类型转换都容易错。
///
/// 算法本身的正确性由共享核心里那 195 个用例负责
/// （`core/audio/src/commonTest`，在 iOS 模拟器上真跑）——
/// **这里不重复测算法**，只测「Swift 能不能正确地用这个 API」。
final class BridgeTests: XCTestCase {

    /// 造一个纯音，采样率默认为 **48 kHz（采集域）**。
    ///
    /// ## 为什么必须是 48000 而不是分析域的 16000
    ///
    /// `PitchAnalyzerBridge.submit` 收的是**采集域**样本 ——
    /// 桥内部会先过 `FirDecimator` 降到 16 kHz 再送 YIN。
    ///
    /// 这里以前写的是 11000（那是「分析域 11 kHz」时代的遗留），
    /// 却把桥构造成 `captureRate: 48000` ——
    /// 等于告诉桥「这是 48 kHz 的信号」，实际是 11 kHz。
    /// 结果 220 Hz 被算成 **480 Hz**、音名从 A3 变成 B4。
    ///
    /// 这个错误只有**真的跑起来**才看得见（XCTest 要真机/模拟器），
    /// 所以本地一直没发现，第一次在 CI 上跑就暴了。
    private func tone(hz: Double, seconds: Double, sampleRate: Int = 48000) -> [Float] {
        let n = Int(seconds * Double(sampleRate))
        return (0..<n).map { i in
            let t = Double(i) / Double(sampleRate)
            return Float(0.5 * sin(2.0 * .pi * hz * t))
        }
    }

    /// 分析器能建起来，参数能设进去。
    func testBridgeInitializes() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        XCTAssertGreaterThan(bridge.inputCapacity, 0)
    }

    /// 曲线点数可以设置（会被夹到合法范围）。
    func testCurvePointsAreClamped() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        bridge.curvePoints = Int32(5)
        XCTAssertEqual(bridge.curvePoints, 16, "太少的点数应该被抬到下限")
        bridge.curvePoints = Int32(99999)
        // 上限是 **4096**，不是 1024。
        // 30 秒窗口需要 62.5 帧/秒 × 30 ≈ 1875 个点，
        // 夹到 1024 的话曲线只覆盖窗口的一部分（这个 bug 修过一次）。
        XCTAssertEqual(bridge.curvePoints, 4096, "太多的点数应该被压到上限")
    }

    /// 喂一段 220 Hz 的纯音，应该能检出接近 220 Hz 的音高。
    ///
    /// 这是**冒烟**：证明「Swift → Kotlin → 算法 → Swift」整条路是通的。
    /// 具体数值的精度由共享核心里那些用例保证。
    func testDetectsPitchFromPureTone() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        let samples = tone(hz: 220, seconds: 0.5)

        // 一次喂一块（每次 1/4 秒）。
        let chunk = samples.count / 2
        var timeNs: Int64 = 0
        for start in stride(from: 0, to: samples.count, by: chunk) {
            let end = min(start + chunk, samples.count)
            let piece = Array(samples[start..<end])
            timeNs += Int64(piece.count) * 1_000_000_000 / 48_000
            // 共享核心要的是 Kotlin 的数组 —— Swift 侧逐个拷过去。
            let kotlin = KotlinFloatArray(size: Int32(piece.count))
            for i in 0..<piece.count {
                kotlin.set(index: Int32(i), value: piece[i])
            }
            bridge.submit(samples: kotlin, count: Int32(piece.count), timeNs: timeNs)
        }

        let hz = bridge.currentHz()
        XCTAssertGreaterThan(hz, 200.0, "应该检出 220 Hz 附近的音高，实际 \(hz)")
        XCTAssertLessThan(hz, 240.0, "应该检出 220 Hz 附近的音高，实际 \(hz)")
    }

    /// 音名换算能跨语言正确传回来。
    func testNoteNameRoundTrip() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        let samples = tone(hz: 220, seconds: 0.5)
        let chunk = samples.count / 2
        var timeNs: Int64 = 0
        for start in stride(from: 0, to: samples.count, by: chunk) {
            let end = min(start + chunk, samples.count)
            let piece = Array(samples[start..<end])
            timeNs += Int64(piece.count) * 1_000_000_000 / 48_000
            // 共享核心要的是 Kotlin 的数组 —— Swift 侧逐个拷过去。
            let kotlin = KotlinFloatArray(size: Int32(piece.count))
            for i in 0..<piece.count {
                kotlin.set(index: Int32(i), value: piece[i])
            }
            bridge.submit(samples: kotlin, count: Int32(piece.count), timeNs: timeNs)
        }

        let note = bridge.currentNoteName()
        XCTAssertFalse(note.isEmpty, "检出音高时应该有音名")
        XCTAssertTrue(note.hasPrefix("A"), "220 Hz 是 A3，实际 \(note)")
    }

    /// 曲线回调能拿到数据。
    func testReadCurveDeliversPoints() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        bridge.curvePoints = 64

        let samples = tone(hz: 220, seconds: 0.5)
        let chunk = samples.count / 2
        var timeNs: Int64 = 0
        for start in stride(from: 0, to: samples.count, by: chunk) {
            let end = min(start + chunk, samples.count)
            let piece = Array(samples[start..<end])
            timeNs += Int64(piece.count) * 1_000_000_000 / 48_000
            // 共享核心要的是 Kotlin 的数组 —— Swift 侧逐个拷过去。
            let kotlin = KotlinFloatArray(size: Int32(piece.count))
            for i in 0..<piece.count {
                kotlin.set(index: Int32(i), value: piece[i])
            }
            bridge.submit(samples: kotlin, count: Int32(piece.count), timeNs: timeNs)
        }

        final class Collector: PitchAnalyzerBridgeCurveListener {
            var count = 0
            var lastHz: Double = 0
            func onPoint(timeNs: Int64, hz: Double, clarity: Double, rms: Double) {
                count += 1
                lastHz = hz
            }
        }
        let collector = Collector()
        bridge.readCurve(listener: collector)
        let count = collector.count
        let lastHz = collector.lastHz
        XCTAssertGreaterThan(count, 0, "曲线回调应该至少拿到一个点")
        XCTAssertGreaterThan(lastHz, 100.0, "最后的点应该是有效音高")
    }

    /// 没喂数据时不能瞎报。
    func testEmptyInputReportsNothing() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        XCTAssertEqual(bridge.currentHz(), 0.0)
        XCTAssertEqual(bridge.currentNoteName(), "")
    }

    /// 窗口统计：中位音高、音域（P95 − P5）、环境响度。
    ///
    /// 纯音的音域应该接近 0（所有帧的 F0 一样），
    /// 而 `max − min` 在真实语音上会被一次八度误判拉宽一个八度 ——
    /// 这就是论文用分位数的原因。
    func testWindowStatsExposeMedianAndRange() {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
        let samples = tone(hz: 220, seconds: 1.0)
        let chunk = samples.count / 2
        var timeNs: Int64 = 0
        for start in stride(from: 0, to: samples.count, by: chunk) {
            let end = min(start + chunk, samples.count)
            let piece = Array(samples[start..<end])
            timeNs += Int64(piece.count) * 1_000_000_000 / 48_000
            let kotlin = KotlinFloatArray(size: Int32(piece.count))
            for i in 0..<piece.count {
                kotlin.set(index: Int32(i), value: piece[i])
            }
            bridge.submit(samples: kotlin, count: Int32(piece.count), timeNs: timeNs)
        }

        XCTAssertGreaterThan(bridge.medianHz(), 200.0, "中位音高应在 220 Hz 附近")
        XCTAssertLessThan(bridge.medianHz(), 240.0, "中位音高应在 220 Hz 附近")
        XCTAssertGreaterThan(bridge.p5Hz(), 200.0, "P5 应在 220 Hz 附近")
        XCTAssertLessThan(bridge.p95Hz(), 240.0, "P95 应在 220 Hz 附近")
        XCTAssertLessThan(bridge.rangeHz(), 10.0, "纯音的音域应该接近 0")
    }
}
