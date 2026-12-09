package com.vera.pinkvoice.audio.platform

import com.vera.pinkvoice.audio.VoiceEnhancer

/**
 * iOS（Swift）侧的**人声增强门面**。
 *
 * ## 它是什么
 *
 * 共享实现 [VoiceEnhancer] 的薄包装：
 * - 清晰度 EQ（3 kHz 峰值提升）；
 * - 自动增益（把人声提到舒服的音量）；
 * - 软限幅（增益把峰值推到满量程时平滑压住）。
 *
 * 参数与 Android 版**完全一致**（[VoiceEnhancer] 是共享的），
 * 所以两端的「返听手感」一样。
 *
 * ## 只影响「耳朵里听到的」
 *
 * 和降噪（[NoiseGateBridge]）一样：分析支路永远看原始信号，
 * 曲线和读数不受增强影响。
 */
class VoiceEnhancerBridge(
    /** 处理时的采样率（Hz）。 */
    sampleRate: Int = 48_000,
) {

    /** 增强器（共享实现）。 */
    private val enhancer = VoiceEnhancer(sampleRate)

    /** 处理缓冲（复用）。 */
    private val buffer = FloatArray(8192)

    /**
     * 增强强度（0..1）。
     *
     * 0 = 关闭（完全透明），1 = 最强。
     * 和 Android 版的滑块是同一个量纲。
     */
    var strength: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            enhancer.strength = field
        }

    /**
     * 处理一段音频（原地不行，返回处理后的样本）。
     *
     * @param samples 输入样本
     * @param count 有效样本数
     * @return 处理后的样本数。强度为 0 时**原样返回**（不拷贝、不处理）。
     */
    fun process(samples: FloatArray, count: Int): FloatArray {
        if (count <= 0) return FloatArray(0)
        if (strength <= 0f) return samples

        val n = minOf(count, buffer.size)
        enhancer.process(samples, n, buffer)
        return buffer.copyOf(n)
    }

    /** 重置（停止监听时调用，避免上一段的残留状态影响下一段）。 */
    fun reset() {
        enhancer.reset()
    }
}
