import AVFoundation
import Foundation

/// 采集数据的**格式统一器** —— 把硬件给的任何格式转成 48 kHz 单声道。
///
/// ## 为什么需要它
///
/// 采集速率**不是 App 能定的** —— 它由当前的音频路由决定：
///
/// | 场景 | 输入采样率 |
/// |---|---|
/// | 手机内置麦克风 | 48 kHz |
/// | **AirPods（蓝牙 HFP 链路）** | **24 kHz** |
/// | 有线耳机 / USB 麦克风 | 44.1 kHz 或 48 kHz |
///
/// 而共享核心（`PitchPipeline`）是按 **48 kHz** 写死的 ——
/// FIR 的抽头数与截止频率都按 48 kHz 算，
/// 喂别的速率进去，读数会整体偏（两端就对不上了）。
///
/// 所以在**采集这一层**把速率统一成 48 kHz：
/// 核心一行都不用改，Android 与 iOS 的读数也就必然一致。
///
/// ## 以前是怎么做的
///
/// 以前是「不是 48 kHz 就不让开」——
/// 结果是**插上 AirPods，整个 App 就用不了**。
/// 路由是用户的行为，App 不该因为它罢工。
///
/// （为什么不改成「按实际速率改核心的参数」：
/// 核心的抽取要求「采集速率是分析速率的整数倍」，
/// 24 kHz → 16 kHz 是 1.5 倍，整不了；
/// 硬凑出来的读数和 Android 对不上，
/// 那比「用不了」更糟 —— 用户会以为是自己唱错了。）
///
/// ## 为什么用系统的 `AVAudioConverter`
///
/// 重采样是**有损**的活（降采样要抗混叠，重采样要插值）。
/// 这个 App 的卖点是读数准，所以不自己手写一个线性插值器，
/// 用系统那个（带抗混叠、vDSP 加速）。
final class CaptureConverter {

    /// 转换器。nil = 直通（硬件给的已经是目标格式，一点开销都没有）。
    private let converter: AVAudioConverter?

    /// 转换器的输出缓冲（**复用** —— 音频线程上不能每块都分配）。
    private var output: AVAudioPCMBuffer?

    /// 目标采样率（48 kHz）。
    let targetRate: Double

    /// 硬件给的输入格式。
    ///
    /// 路由变了（插上 AirPods）它就变了 ——
    /// 转换器要按新格式重建（见 `AudioEngine`）。
    private(set) var inputFormat: AVAudioFormat

    /// 建一个转换器。
    ///
    /// - Parameters:
    ///   - inputFormat: 硬件给的采集格式。
    ///   - targetRate: 目标采样率（48 kHz）。
    ///   - maxInputFrames: 一块采集数据最多多少帧 —— 用来定输出缓冲的容量。
    /// - Returns: 建不出来（格式不被系统支持）时返回 nil。
    init?(inputFormat: AVAudioFormat, targetRate: Double, maxInputFrames: Int) {
        self.inputFormat = inputFormat
        self.targetRate = targetRate

        // 已经是目标格式了 → 直通，不建转换器。
        if inputFormat.sampleRate == targetRate && inputFormat.channelCount == 1 {
            converter = nil
            output = nil
            return
        }

        let target = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: targetRate,
            channels: 1,
            interleaved: false
        )
        guard let target, let conv = AVAudioConverter(from: inputFormat, to: target) else {
            return nil
        }
        converter = conv

        // 输出缓冲的容量：按比例放大，再加 4096 帧余量
        // （转换器内部会缓存一点样本，头几块的产出可能比理论值多）。
        let ratio = targetRate / max(inputFormat.sampleRate, 1)
        let capacity = AVAudioFrameCount(ceil(Double(maxInputFrames) * ratio) + 4096)
        guard let buffer = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: capacity) else {
            return nil
        }
        output = buffer
    }

    /// 需要转换吗（false = 直通）。
    var needsConversion: Bool { converter != nil }

    /// 输入格式变了没有（路由变了）。
    ///
    /// 变了就得重建转换器 —— 拿旧格式的转换器去处理新格式的数据，
    /// 出来的声音是错的（而且不会报错，只是读数偏）。
    func matches(_ format: AVAudioFormat) -> Bool {
        format.sampleRate == inputFormat.sampleRate
            && format.channelCount == inputFormat.channelCount
    }

    /// 转换一块采集数据。
    ///
    /// - Returns: (样本, 有效样本数)。样本是**新分配**的数组，
    ///   调用方可以安全持有（音频线程上每块分配一次 ——
    ///   和以前的实现一样，不是新引入的开销）。
    func convert(_ input: AVAudioPCMBuffer) -> (samples: [Float], count: Int)? {
        // ---- 直通 ----
        guard let converter, let output else {
            guard let data = input.floatChannelData else { return nil }
            let n = Int(input.frameLength)
            guard n > 0 else { return nil }
            return (Array(UnsafeBufferPointer(start: data[0], count: n)), n)
        }

        // ---- 转换 ----
        //
        // `AVAudioConverter` 的输入是**拉取式**的：它问我们要数据，
        // 我们给一块。同一块**只能给一次** ——
        // 给两次就等于把同一段声音播两遍。
        //
        // 第一次调用之后我们返回 `.noDataNow`（暂时没数据了），
        // 转换器会把这一块的输入**消费完**，
        // 剩下的转换（内部缓存的那点样本）在下一次调用时吐出来。
        var provided = false
        var error: NSError?
        output.frameLength = 0
        let status = converter.convert(to: output, error: &error) { _, outStatus in
            if provided {
                outStatus.pointee = .noDataNow
                return nil
            }
            provided = true
            outStatus.pointee = .haveData
            return input
        }

        switch status {
        case .haveData, .inputRanDry:
            // `.inputRanDry` = 「输入都吃完了，但产出的数据不够填满输出缓冲」
            // —— 连续采集时这是**正常**状态（下一块会补上）。
            break
        case .endOfStream, .error:
            return nil
        @unknown default:
            return nil
        }

        guard let data = output.floatChannelData else { return nil }
        let n = Int(output.frameLength)
        guard n > 0 else { return nil }
        return (Array(UnsafeBufferPointer(start: data[0], count: n)), n)
    }
}
