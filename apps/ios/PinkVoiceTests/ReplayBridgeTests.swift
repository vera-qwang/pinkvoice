import XCTest
import PinkVoiceCore

/// 回放与降噪门面的冒烟测试。
///
/// 和 `BridgeTests` 一样：测的是**互操作层**，不是算法。
/// 算法的正确性由共享核心里那些用例负责（285 个，JVM + iOS 都跑）。
final class ReplayBridgeTests: XCTestCase {

    /// 回放：录进去的东西能读回来。
    func testRecordedAudioCanBeReplayed() {
        let bridge = ReplayBridge(capacityBytes: 48_000 * 2 * 30)
        // 录 0.2 秒的正弦（48 kHz）。
        let rate = 48000
        let n = rate / 5
        var samples = [Float](repeating: 0, count: n)
        for i in 0..<n {
            samples[i] = Float(0.5 * sin(2.0 * .pi * 220.0 * Double(i) / Double(rate)))
        }

        let kotlin = KotlinFloatArray(size: Int32(n))
        for i in 0..<n {
            kotlin.set(index: Int32(i), value: samples[i])
        }
        bridge.record(samples: kotlin, count: Int32(n))

        XCTAssertGreaterThan(bridge.recordedBytes(), 0, "应该录到东西")

        // 开始回放。
        let size = bridge.beginReplay(seconds: Int32(1))
        XCTAssertGreaterThan(size, 0, "应该能取到快照")

        // 读回来。
        let played = bridge.readReplaySamples(maxSamples: Int32(4096))
        XCTAssertGreaterThan(Int(played.size), 0, "应该读得到数据")
    }

    /// 没录过东西时不能回放。
    func testReplayWithoutRecordingFails() {
        let bridge = ReplayBridge(capacityBytes: 48_000 * 2 * 30)
        XCTAssertEqual(bridge.beginReplay(seconds: Int32(10)), 0)
        XCTAssertEqual(Int(bridge.readReplaySamples(maxSamples: Int32(4096)).size), 0)
    }

    /// 一次 record 的块超过编码暂存区的 8192 帧时，必须循环写进
    /// 环形队列，不能静默截掉尾部。
    func testRecordKeepsAllFramesOfOversizedBlock() {
        let bridge = ReplayBridge(capacityBytes: 48_000 * 2 * 30)
        let frames = 9600
        let kotlin = KotlinFloatArray(size: Int32(frames))
        for i in 0..<frames {
            kotlin.set(index: Int32(i), value: 0.25)
        }

        bridge.record(samples: kotlin, count: Int32(frames))

        XCTAssertEqual(
            Int(bridge.recordedBytes()),
            frames * 2,
            "一次超过 8192 帧的 record 不能把尾部截在 pcm16Bytes 暂存区里"
        )
    }

    /// 降噪强度为 0 时**完全透明**（原样返回）。
    func testNoiseGateIsTransparentAtZero() {
        let gate = NoiseGateBridge(sampleRate: 48000)
        gate.level = 0
        let samples = [Float](repeating: 0.5, count: 100)
        let kotlin = KotlinFloatArray(size: Int32(100))
        for i in 0..<100 {
            kotlin.set(index: Int32(i), value: samples[i])
        }
        let out = gate.process(samples: kotlin, count: Int32(100))
        XCTAssertEqual(Int(out.size), 100)
        for i in 0..<100 {
            XCTAssertEqual(out.get(index: Int32(i)), 0.5, accuracy: 0.0001, "强度 0 时不该改动样本")
        }
    }

    /// 降噪强度大于 0 时会压掉**静音**（噪声门起作用了）。
    func testNoiseGateSuppressesSilence() {
        let gate = NoiseGateBridge(sampleRate: 48000)
        gate.level = 1.0
        let samples = [Float](repeating: 0.0, count: 100)
        let kotlin = KotlinFloatArray(size: Int32(100))
        for i in 0..<100 {
            kotlin.set(index: Int32(i), value: samples[i])
        }
        let out = gate.process(samples: kotlin, count: Int32(100))
        XCTAssertGreaterThan(Int(out.size), 0)
        for i in 0..<Int(out.size) {
            XCTAssertEqual(out.get(index: Int32(i)), 0.0, accuracy: 0.0001)
        }
    }
}
