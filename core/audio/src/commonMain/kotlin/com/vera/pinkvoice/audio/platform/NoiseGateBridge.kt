package com.vera.pinkvoice.audio.platform

import com.vera.pinkvoice.audio.NoiseGate

/**
 * iOS（Swift）侧的**降噪门面**。
 *
 * ## 降噪只影响「耳朵里听到的」
///
/// 噪声门 + 高通会压掉环境底噪（空调、远处说话、风扇），
 * 但**分析必须看原始信号** ——
 * 降噪会把安静段整段清零，而 YIN 在大段静音里找不到周期，
 * 读数会变成「—」。
 *
 * 所以降噪只在**播放路径**上做，分析路径永远用原始信号。
 * （Android 版是同一套逻辑，见 `VoiceEngine` 的采集循环。）
 *
 * ## 它是什么
///
/// 一个噪声门 + 一阶高通：
/// - 噪声门：低于门限的样本直接压到 0（门限随「降噪强度」滑块变）；
/// - 高通：20–80 Hz（随强度变），去掉低频的隆隆声。
///
/// 参数与 Android 版**完全一致**（`NoiseGate` 是共享的），
/// 所以两端的「降噪手感」一样。
 */
class NoiseGateBridge(
    /** 处理时的采样率（Hz）。 */
    sampleRate: Int = 48_000,
) {

    /** 噪声门（共享实现）。 */
    private val gate = NoiseGate(sampleRate)

    /** 处理缓冲（复用）。 */
    private val buffer = FloatArray(8192)

    /**
     * 降噪强度（0..1）。
     *
     * 0 = 不降噪（完全透明），1 = 最强。
     * 和 Android 版的滑块是同一个量纲。
     */
    var level: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            gate.level = field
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
        if (level <= 0f) return samples

        val n = minOf(count, buffer.size)
        gate.process(samples, n, buffer)
        return buffer.copyOf(n)
    }

    /** 重置（停止监听时调用，避免上一段的残留状态影响下一段）。 */
    fun reset() {
        gate.reset()
    }
}
