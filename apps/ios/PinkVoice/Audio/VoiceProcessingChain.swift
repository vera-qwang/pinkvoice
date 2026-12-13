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

    /// 降噪强度（0 = 完全旁路）。
    var noiseReductionLevel: Float = 0 {
        didSet { gate.level = noiseReductionLevel }
    }

    /// 人声增强强度（0 = 完全旁路，1 = 最强）。
    var voiceEnhanceLevel: Float = 0 {
        didSet { enhancer.strength = voiceEnhanceLevel }
    }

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
