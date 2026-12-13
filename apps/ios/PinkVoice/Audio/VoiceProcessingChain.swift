import Foundation
import PinkVoiceCore

/// 人声处理链：**降噪 → 人声增强**（共享核心实现，参数与 Android 版一致）。
///
/// ## 为什么要抽成一个类
///
/// 同一条链**返听和回放都要走**。
///
/// 之前它内联在 `MonitorPlayer` 里，只有返听过 —— 回放直接播**录到的干声**：
///
/// - 手机麦克风的原始电平只有约 **-45 dBFS**（`docs/technical-notes.md` 有实测），
///   人声增强那条链会把它抬到能听清的音量（实测 **+8 dB**，再补 3 kHz 清晰度）。
///   少了这一步，回放听起来就是「又轻又薄、像没声音」；
/// - Android 那边的回放支路是**降噪 + 增强 + 音量全过**的
///   （`VoiceEngine` 的回放分支），所以这是两端不一致。
///
/// 现在两边共用这一份实现，改参数只需要改一处。
///
/// ## 线程
///
/// `process` 在**音频线程**上跑（返听的回调和回放的 pump 都在渲染线程），
/// 所以内部缓冲全部复用、不每块分配 —— 音频线程上的分配会造成爆音。
final class VoiceProcessingChain {

    /// 降噪（共享实现）。
    private let gate = NoiseGateBridge(sampleRate: 48000)

    /// 人声增强（共享实现）。
    private let enhancer = VoiceEnhancerBridge(sampleRate: 48000)

    /// 给 Kotlin 传数据的复用数组（两段各一个，互不干扰）。
    private var gateInput: KotlinFloatArray?
    private var enhancerInput: KotlinFloatArray?

    /// 处理结果的复用缓冲。
    private var gateScratch: [Float] = []
    private var enhancerScratch: [Float] = []
    private var gainScratch: [Float] = []

    /// 峰值限幅器（软件增益时用）。
    private var limiter = PeakLimiter()

    /// 降噪强度（0 = 完全旁路）。
    var noiseReductionLevel: Float = 0 {
        didSet { gate.level = noiseReductionLevel }
    }

    /// 人声增强强度（0 = 完全旁路，1 = 最强）。
    var voiceEnhanceLevel: Float = 0 {
        didSet { enhancer.strength = voiceEnhanceLevel }
    }

    /// 软件增益（1.0 = 不放大）。
    ///
    /// 音量的**硬件上限是 1.0**（`AVAudioPlayerNode.volume`），
    /// 超过 100% 的部分只能在这里乘上去 —— 和 Android 的
    /// `applyPcm16Gain` 是同一个思路。
    ///
    /// 配 `tanh` 软削波：增益大时被压住，不会硬爆
    ///（Android 那边是硬 clip，满了会破音）。
    var gain: Float = 1 {
        didSet { gain = max(1, min(Self.maxGain, gain)) }
    }

    /// 软件增益上限（4 倍 = **+12 dB**）。
    ///
    /// 超过 100% 的部分都是软件增益。上限由「还听得出是增益而不是压缩」决定：
    /// 再高的话，安静段落也会撞上限幅器，听起来就是「压扁」而不是「更响」。
    static let maxGain: Float = 4

    /// 处理一段 **48 kHz 单声道**样本。
    ///
    /// - Note: 返回的是**内部缓冲**（下次调用会被覆盖）——
    ///   调用方拿到之后要立刻用掉，不要存着。
    /// - Returns: 处理后的数据与长度。
    func process(_ samples: [Float], count: Int) -> (samples: [Float], count: Int) {
        guard count > 0 else { return (samples, 0) }

        var source = samples
        var sourceCount = count

        // 降噪。放在增强**之前** ——
        // 先把环境底噪压掉，剩下的才是人声，
        // 自动增益才不会把空调/风扇一起抬起来。
        if noiseReductionLevel > 0 {
            let input = buffer(&gateInput, count: sourceCount)
            for i in 0..<sourceCount {
                input.set(index: Int32(i), value: source[i])
            }
            let processed = gate.process(samples: input, count: Int32(sourceCount))
            let n = Int(processed.size)
            copyOut(processed, into: &gateScratch)
            source = gateScratch
            sourceCount = n
        }

        // 人声增强。
        if voiceEnhanceLevel > 0 {
            let input = buffer(&enhancerInput, count: sourceCount)
            for i in 0..<sourceCount {
                input.set(index: Int32(i), value: source[i])
            }
            let processed = enhancer.process(samples: input, count: Int32(sourceCount))
            let n = Int(processed.size)
            copyOut(processed, into: &enhancerScratch)
            source = enhancerScratch
            sourceCount = n
        }

        // 软件增益（> 1 才处理）。
        //
        // ## 为什么不是 `tanh`
        //
        // `tanh(x * g)` 是**波形整形**：信号一旦接近满刻度就进入非线性区，
        // 产生谐波失真 —— 用户实测「200% 音质比较差」就是这个。
        // 而且回放那条链的峰值本来就归一化到 0.95，
        // `tanh(0.95) = 0.74` 等于**既压小 2.3 dB 又失真**。
        //
        // 改成**峰值限幅器**：平时原样放大，只在超过上限的那几个样本上
        // 瞬间压增益（快攻慢放），波形形状不变 → 干净得多。
        if gain > 1.001 {
            ensureScratch(&gainScratch, count: sourceCount)
            for i in 0..<sourceCount {
                gainScratch[i] = source[i] * gain
            }
            limiter.process(&gainScratch, count: sourceCount)
            return (gainScratch, sourceCount)
        }

        return (source, sourceCount)
    }

    // MARK: - 内部

    /// 拿一个够大的 Kotlin 数组（容量只增不减）。
    private func buffer(_ slot: inout KotlinFloatArray?, count: Int) -> KotlinFloatArray {
        if let existing = slot, Int(existing.size) >= count {
            return existing
        }
        let created = KotlinFloatArray(size: Int32(count))
        slot = created
        return created
    }

    /// 确保复用缓冲够大。
    private func ensureScratch(_ scratch: inout [Float], count: Int) {
        if scratch.count < count {
            scratch = [Float](repeating: 0, count: count)
        }
    }

    /// 把 Kotlin 数组拷进 Swift 的复用缓冲。
    private func copyOut(_ array: KotlinFloatArray, into scratch: inout [Float]) {
        let n = Int(array.size)
        if scratch.count < n {
            scratch = [Float](repeating: 0, count: n)
        }
        for i in 0..<n {
            scratch[i] = array.get(index: Int32(i))
        }
    }
}

/// 峰值限幅器。
///
/// ## 为什么不用 `tanh` / 硬 clip
///
/// - `tanh`：波形整形，接近满刻度就产生谐波（听感「毛」「破」）；
/// - 硬 clip：更糟，奇次谐波 + 混叠。
///
/// 这里只做**增益衰减**：平时 1:1 放大，只在样本要超过 [ceiling] 的瞬间
/// 把增益压下去（快攻），之后慢慢放回来（慢放）。波形形状不变，
/// 所以人声不会被「变扁」，只在峰值处瞬间收一点。
struct PeakLimiter {

    /// 上限（留 0.5 dB 余量给采样间峰值）。
    var ceiling: Float = 0.94

    /// 峰值包络（用于算需要多少衰减）。
    private var envelope: Float = 0

    /// 当前增益衰减量（1 = 不衰减）。
    private var reduction: Float = 1

    /// 攻击系数。
    ///
    /// 用真实录音（仓库里的 `e.wav`）离线扫过一遍（增益 4 倍）：
    ///
    /// | attack | 输出峰值 | RMS 增益 |
    /// |---|---|---|
    /// | 0.35 | **1.042**（超满刻度，播放器会硬削） | +7.4 dB |
    /// | **0.60** | **0.983**（安全） | **+7.3 dB** |
    /// | 0.85 | 0.953 | +7.3 dB |
    ///
    /// 取 0.60：既不让峰值冲出刻度，又把响度增益完整保住。
    private let attack: Float = 0.60

    /// 释放系数。
    ///
    /// ## 为什么是 ~15 ms 而不是「越慢越稳」
    ///
    /// 之前是 0.0002（约 **120 ms**）。单增益限幅器一旦介入，
    /// 增益会**保持被压低 120 ms** —— 人声的峰值间隔只有 5~20 ms，
    /// 等于整段都被按住了。真机实测：「音量 100% 和 400% 听起来一样」
    /// 就是这个原因（多出来的增益全被限幅器吃掉了）。
    ///
    /// 改成 15 ms（0.0014 @48 kHz）后，每个峰值只被压很短一下，
    /// 峰值之间的主体照常放大 → 响度真的上去了。
    /// 代价是峰值处的增益波动会带来一点点失真（这是「更响」必然的交换）。
    private let release: Float = 0.0014

    /// 原地处理。
    mutating func process(_ samples: inout [Float], count: Int) {
        let n = min(count, samples.count)
        for i in 0..<n {
            let x = samples[i]
            let a = abs(x)

            // 峰值跟随：瞬时上升、缓慢下降。
            envelope = a > envelope ? a : envelope * (1 - release)

            // 这一样本需要的衰减量。
            let needed: Float = a > ceiling ? ceiling / a : 1

            if needed < reduction {
                // 快攻：立刻压下去。
                reduction += (needed - reduction) * attack
            } else {
                // 慢放：慢慢回到 1。
                reduction += (1 - reduction) * release
            }

            samples[i] = x * reduction
        }
    }
}

/// 人声响度压缩器。
///
/// ## 解决什么问题
///
/// 回放的峰值早就顶到满刻度了（数字侧没有余量），但用户的实际痛点是：
/// **「系统音量开到中等就听不清，必须拉满」** —— 而这会让人在切到别的
/// App 时被吓一跳。
///
/// 数字侧不能再放大（会削顶），能动的只有**平均电平**：
/// 把动态压下来（峰值因数 13.7 dB → 8.3 dB），同样峰值下平均能量高 6 dB，
/// 于是任何系统音量下都能听清。
///
/// 参数是用仓库里的真实录音（`e.wav`）离线扫出来的：
///
/// | thr | ratio | makeup | 输出峰值 | RMS 提升 |
/// |---|---|---|---|---|
/// | -20 | 4 | +12 | 0.967 | +4.7 dB |
/// | **-19** | **4** | **+13** | **0.976** | **+6.2 dB** |
/// | -18 | 5 | +13 | 0.979 | +6.4 dB |
///
/// 取中间那组：+6 dB（听感约"响一倍"），峰值仍留 2% 余量。
struct LoudnessCompressor {

    /// 起压点（dBFS）：低于它不压缩。
    var thresholdDb: Float = -19

    /// 压缩比：超过起压点后 4:1。
    var ratio: Float = 4

    /// 补偿增益（dB）：把压小的整体抬回来。
    var makeupDb: Float = 13

    /// 攻击时间常数（10 ms）—— 抓得住音节，又不会削掉起音。
    private let attackCoef: Float = 0.0021
    /// 释放时间常数（150 ms）—— 比音节的间隔长，避免"抽吸"。
    private let releaseCoef: Float = 0.00014

    /// 平滑后的峰值包络（线性）。
    private var envelope: Float = 0

    /// 原地处理。
    mutating func process(_ samples: inout [Float], count: Int) {
        let n = min(count, samples.count)
        let slope = 1 - 1 / ratio
        for i in 0..<n {
            let x = samples[i]
            let a = abs(x)

            // 峰值包络：上升快（攻击）、下降慢（释放）。
            envelope += (a - envelope) * (a > envelope ? attackCoef : releaseCoef)

            // 超过起压点的那部分，按比例压下去。
            var gainDb: Float = 0
            if envelope > 0.0001 {
                let envDb = 20 * log10(envelope)
                if envDb > thresholdDb {
                    gainDb = (thresholdDb - envDb) * slope
                }
            }
            samples[i] = x * pow(10, (gainDb + makeupDb) / 20)
        }
    }
}
