import Foundation

/// 返听音量的**刻度换算**：界面上的 0–100% ↔ 底下的增益 1–4 倍。
///
/// ## 为什么要有这一层
///
/// 底下的**增益**是 1–4 倍：硬件音量（`AVAudioPlayerNode.volume`）封顶 1.0，
/// 超过 100% 的部分只能走软件增益（见 `VoiceProcessingChain.maxGain`）。
///
/// 而界面上写「400%」很奇怪 —— 没人会把音量开到 400%，
/// 那看着像「是不是坏了」。所以界面改成 0–100% 的刻度。
///
/// ## 为什么**不是**线性的
///
/// 三个锚点是这么定的：
///
/// | 界面刻度 | 增益 | 含义 |
/// |---|---|---|
/// | **0%** | 1.0× | 硬件音量拉满，没有额外增益 |
/// | **50%** | 1.5× | 默认（+3.5 dB） |
/// | **100%** | 4.0× | 上限（+12 dB） |
///
/// 前一半只跨 1.0→1.5（细腻），后一半跨 1.5→4.0（跨度大）。
/// 要的就是这个：**常用的那一段给细，大幅度的空间给足**。
///
/// 换句话说：线性刻度（0–100 ↔ 1–4）会把默认落在 17%，
/// 滑块长期贴着左边，右边一大段几乎没人去；
/// 现在这样默认正好在中间。
///
/// ## 存的还是增益
///
/// `Prefs` 里存的是**增益**（1–4），不是刻度 ——
/// 换了刻度也不需要迁移用户的设置：老值 1.5 读出来还是 1.5，
/// 只是显示成 50% 了。
enum VolumeScale {

    /// 刻度的上限（界面上的 100%）。
    static let displayMax: Double = 100

    /// 增益的下限（界面上的 0%）。
    static let gainMin: Double = 1.0

    /// 增益的上限（界面上的 100%）—— 和 `VoiceProcessingChain.maxGain` 一致。
    static let gainMax: Double = 4.0

    /// 默认增益（界面上的 50%）。
    static let defaultGain: Double = 1.5

    /// 中间锚点：界面 50% 对应的增益。
    private static let midGain: Double = 1.5
    private static let midDisplay: Double = 50

    /// 刻度（0…100）→ 增益（1…4）。
    ///
    /// - Parameter display: 界面刻度，超界会被夹回 [0, 100]。
    /// - Returns: 实际增益倍率。
    static func gain(forDisplay display: Double) -> Double {
        let d = min(max(display, 0), displayMax)
        if d <= midDisplay {
            // 前一半：0…50 ↔ 1.0…1.5（每格 0.01 倍）
            return gainMin + d * (midGain - gainMin) / midDisplay
        }
        // 后一半：50…100 ↔ 1.5…4.0（每格 0.05 倍）
        return midGain + (d - midDisplay) * (gainMax - midGain) / (displayMax - midDisplay)
    }

    /// 增益（1…4）→ 刻度（0…100）。
    ///
    /// - Parameter gain: 实际增益倍率，超界会被夹回 [1, 4]。
    /// - Returns: 界面刻度。
    static func display(forGain gain: Double) -> Double {
        let g = min(max(gain, gainMin), gainMax)
        if g <= midGain {
            // 前一半：1.0…1.5 ↔ 0…50
            return (g - gainMin) * midDisplay / (midGain - gainMin)
        }
        // 后一半：1.5…4.0 ↔ 50…100
        return midDisplay + (g - midGain) * (displayMax - midDisplay) / (gainMax - midGain)
    }
}
