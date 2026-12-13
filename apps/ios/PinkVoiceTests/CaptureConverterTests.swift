import AVFoundation
import XCTest
import PinkVoiceCore

/// 采集格式转换器（`CaptureConverter`）的测试。
///
/// ## 为什么要有这些用例
///
/// 真机上插上 AirPods 之后，采集速率会从 48 kHz 变成 **24 kHz**
/// （蓝牙 HFP 链路给不了 48 kHz）。
/// 以前 App 直接罢工：
///
/// ```
/// 采集采样率是 24000 Hz，不是预期的 48000 Hz —— 换设备或音频路由再试。
/// ```
///
/// 这些用例把那条路**在模拟器上跑一遍**：
/// 24 kHz 的声音进去，48 kHz 的声音出来，而且**音高不变**。
///
/// 音高用共享核心（`PitchAnalyzerBridge`）来量 ——
/// 这样测的就是**真实的链路**（转换 → 抽取 → YIN），
/// 而不是自己写个频率估计器（那测不出「下游拿到的是不是对的信号」）。
final class CaptureConverterTests: XCTestCase {

    /// 造一块正弦波（指定采样率与声道数）。
    private func makeBuffer(
        hz: Double,
        frames: Int,
        rate: Double,
        channels: Int = 1
    ) -> AVAudioPCMBuffer {
        let format = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: rate,
            channels: AVAudioChannelCount(channels),
            interleaved: false
        )!
        let buffer = AVAudioPCMBuffer(
            pcmFormat: format,
            frameCapacity: AVAudioFrameCount(frames)
        )!
        buffer.frameLength = AVAudioFrameCount(frames)
        let data = buffer.floatChannelData!
        for ch in 0..<channels {
            for i in 0..<frames {
                let t = Double(i) / rate
                data[ch][i] = Float(0.5 * sin(2 * .pi * hz * t))
            }
        }
        return buffer
    }

    /// 从一块缓冲里切出一段（换个缓冲装着，格式不变）。
    private func slice(
        _ buffer: AVAudioPCMBuffer,
        from: Int,
        count: Int
    ) -> AVAudioPCMBuffer {
        let format = buffer.format
        let out = AVAudioPCMBuffer(
            pcmFormat: format,
            frameCapacity: AVAudioFrameCount(count)
        )!
        out.frameLength = AVAudioFrameCount(count)
        let src = buffer.floatChannelData!
        let dst = out.floatChannelData!
        for ch in 0..<Int(format.channelCount) {
            for i in 0..<count {
                dst[ch][i] = src[ch][from + i]
            }
        }
        return out
    }

    /// 把一整块缓冲按 `block` 帧一段喂给转换器，返回转换后的样本。
    ///
    /// 这模拟采集回调的样子 —— **一块一块**喂，
    /// 因为转换器内部会缓存一点样本（分块喂和一次喂完，结果不一样）。
    private func convert(
        _ converter: CaptureConverter,
        buffer: AVAudioPCMBuffer,
        block: Int
    ) -> [Float] {
        var output: [Float] = []
        let total = Int(buffer.frameLength)
        var offset = 0
        while offset < total {
            let n = min(block, total - offset)
            let piece = slice(buffer, from: offset, count: n)
            if let (samples, count) = converter.convert(piece) {
                output.append(contentsOf: samples.prefix(count))
            }
            offset += n
        }
        return output
    }

    /// 把 48 kHz 的样本喂给共享核心，量出检出的音高。
    private func detectPitch(_ samples: [Float]) -> Double {
        let bridge = PitchAnalyzerBridge(captureRate: 48000, analysisRate: 16000)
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
        return bridge.currentHz()
    }

    /// **24 kHz（AirPods）→ 48 kHz**：样本数翻倍，音高不变。
    ///
    /// 这条就是真机上出错的场景。
    func testConverts24kTo48kKeepingPitch() throws {
        let rate = 24_000.0
        let hz = 220.0
        let frames = 24_000
        let source = makeBuffer(hz: hz, frames: frames, rate: rate)

        let converter = try XCTUnwrap(
            CaptureConverter(inputFormat: source.format, targetRate: 48_000, maxInputFrames: 1024)
        )
        XCTAssertTrue(converter.needsConversion, "24 kHz 不是目标速率，应该走转换")

        let output = convert(converter, buffer: source, block: 1024)

        // 样本数应该翻倍（转换器内部会缓存一点，差个几百帧是正常的）。
        XCTAssertTrue(
            abs(output.count - frames * 2) < 4096,
            "24 kHz → 48 kHz 之后样本数应该翻倍，实际 \(output.count)（输入 \(frames)）"
        )

        // 音高不能变 —— 这才是转换器的意义。
        let detected = detectPitch(output)
        XCTAssertGreaterThan(detected, 210.0, "转换之后应该还是 220 Hz，实际 \(detected)")
        XCTAssertLessThan(detected, 230.0, "转换之后应该还是 220 Hz，实际 \(detected)")
    }

    /// **48 kHz 单声道 → 直通**：一个样本都不能变。
    ///
    /// 内置麦就是这个格式 —— 它是**最常见**的路径，
    /// 不能因为加了转换层就把原来的行为改掉。
    func test48kMonoPassesThroughUnchanged() throws {
        let frames = 4096
        let source = makeBuffer(hz: 220, frames: frames, rate: 48_000)

        let converter = try XCTUnwrap(
            CaptureConverter(inputFormat: source.format, targetRate: 48_000, maxInputFrames: 1024)
        )
        XCTAssertFalse(converter.needsConversion, "48 kHz 单声道应该直通")

        let output = convert(converter, buffer: source, block: 1024)
        XCTAssertEqual(output.count, frames)

        let original = source.floatChannelData![0]
        for i in 0..<frames {
            XCTAssertEqual(output[i], original[i], accuracy: 1e-6, "直通不能改样本")
        }
    }

    /// **立体声 → 单声道**：两声道同样的声音，出来还是那个声音。
    ///
    /// 有些外接设备给的是双声道 —— 以前直接报「采集是 2 声道」。
    func testStereoBecomesMono() throws {
        let frames = 8192
        let source = makeBuffer(hz: 220, frames: frames, rate: 24_000, channels: 2)

        let converter = try XCTUnwrap(
            CaptureConverter(inputFormat: source.format, targetRate: 48_000, maxInputFrames: 1024)
        )
        let output = convert(converter, buffer: source, block: 1024)

        XCTAssertTrue(abs(output.count - frames * 2) < 4096, "样本数应该翻倍")

        let detected = detectPitch(output)
        XCTAssertGreaterThan(detected, 210.0, "双声道转单声道之后音高应该不变，实际 \(detected)")
        XCTAssertLessThan(detected, 230.0, "双声道转单声道之后音高应该不变，实际 \(detected)")
    }

    /// 路由变了（插上 AirPods）时，转换器要能认出来。
    ///
    /// 认不出来的话就会拿旧格式的转换器去处理新格式的数据 ——
    /// **不会报错**，只会让读数悄悄变错。
    func testDetectsFormatChange() throws {
        let mono24 = makeBuffer(hz: 220, frames: 1024, rate: 24_000)
        let converter = try XCTUnwrap(
            CaptureConverter(inputFormat: mono24.format, targetRate: 48_000, maxInputFrames: 1024)
        )
        XCTAssertTrue(converter.matches(mono24.format), "同一个格式应该匹配")

        let mono48 = makeBuffer(hz: 220, frames: 1024, rate: 48_000)
        XCTAssertFalse(converter.matches(mono48.format), "换了采样率应该不匹配")

        let stereo48 = makeBuffer(hz: 220, frames: 1024, rate: 48_000, channels: 2)
        XCTAssertFalse(converter.matches(stereo48.format), "换了声道数应该不匹配")
    }
}
