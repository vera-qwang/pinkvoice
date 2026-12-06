package com.vera.pinkvoice.audio.platform

import com.vera.pinkvoice.audio.AudioMemoryRecorder
import com.vera.pinkvoice.audio.applyPcm16Gain
import com.vera.pinkvoice.audio.ReplayBuffer
import kotlin.concurrent.Volatile

/**
 * iOS（Swift）侧的**回放门面**。
 *
 * ## 回放是什么
 *
 * 把**刚才那几秒**的声音再播一遍 —— 用来对比「我刚才唱的」和「录音里是什么」。
 *
 * 内存回放，**只在内存里**，App 一关就没了 —— 不落盘、不上传。
 * （Android 版是同一个承诺，见 README 的隐私章节。）
 *
 * ## 它管什么
 *
 * | 在这里 | 不在这里 |
 * |---|---|
 * | 录音环形缓冲（[AudioMemoryRecorder]） | 播放（Swift 侧） |
 * | 回放快照与进度（[ReplayBuffer]） | 线程编排（各平台自持） |
 * | PCM16 ↔ Float 转换 | |
 * | 回放时喂给分析的信号 | |
 *
 * ## 回放时图形要跟着回放走
 *
 * 这是 Android 版特意做过的：回放期间，曲线、频谱图和读数都要显示
 * **正在播放的那一段**，而不是实时麦克风里的声音。
 *
 * 所以这里提供一个「回放优先」的信号源 ——
 * Swift 侧在回放期间用它喂分析，图形自然就跟着走了。
 */
class ReplayBridge(
    /** 环形缓冲的容量（字节）。 */
    capacityBytes: Int = 48_000 * 2 * 30,
) {

    /** 录音环形缓冲（只在内存里）。 */
    private val recorder = AudioMemoryRecorder(capacityBytes)

    /** 回放缓冲（当前正在播放的快照）。 */
    private val buffer = ReplayBuffer(capacityBytes)

    /**
     * 回放是否正在播放。
     *
     * Swift 侧据此决定「分析喂哪一路信号」。
     */
    @Volatile
    var isPlaying: Boolean = false
        private set

    /** 回放的采样率。 */
    val sampleRate: Int = 48_000

    /**
     * 录一段音频。
     *
     * @param samples Float 样本（-1..1）
     * @param count 有效样本数
     */
    fun record(samples: FloatArray, count: Int) {
        if (count <= 0) return
        val bytes = pcm16Bytes
        val n = minOf(count, samples.size, bytes.size / 2)
        for (i in 0 until n) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        recorder.write(bytes, 0, n * 2)
    }

    /** 录音缓冲的复用区（避免每次分配）。 */
    private val pcm16Bytes = ByteArray(16_384)

    /** 解码用的复用区。 */
    private val decodedSamples = FloatArray(8_192)

    /**
     * 开始回放：取最近 [seconds] 秒的快照。
     *
     * @return 快照的字节数。0 = 没录到声音（回放不了）。
     */
    fun beginReplay(seconds: Int): Int {
        val want = seconds.coerceIn(1, 30) * sampleRate * 2
        val available = recorder.availableBytes()
        val size = minOf(want, available)
        if (size <= 0) return 0

        val snapshot = ByteArray(size)
        val got = recorder.snapshotRecent(snapshot, 0, size)
        if (got <= 0) return 0

        val start = buffer.begin(snapshot)
        if (start < 0) return 0
        isPlaying = true
        return got
    }

    /**
     * 读一段回放数据，**解码成 Float 样本**。
     *
     * ## 为什么在 Kotlin 这边解码
     *
     * Swift 侧的 `KotlinFloatArray` 只能逐个元素读
     * （`get(index:)` 返回的是普通 C `float`，不是装箱的 `NSNumber` ——
     * 每次跨语言调用大约 20 ns，48 kHz 下也就 0.2% CPU，可以接受）。
     *
     * 但如果让 Swift 自己做 PCM16 → Float 的转换，就得先把**字节**传过来
     * （`KotlinByteArray`），那又是一层逐元素拷贝。
     *
     * 所以在 Kotlin 这边一次做完：读字节 → 解码 → 返回 `FloatArray`，
     * Swift 侧只逐个读一次。
     *
     * @return 解码后的样本。**空数组 = 放完了**。
     */
    fun readReplaySamples(maxSamples: Int = decodedSamples.size): FloatArray {
        if (!isPlaying) return FloatArray(0)

        // 按调用方要的个数读 —— 见 `ReplayBuffer.read` 的说明。
        val want = maxSamples.coerceIn(1, decodedSamples.size)
        val got = buffer.read(pcm16Bytes, want * 2)
        if (got <= 0) {
            isPlaying = false
            return FloatArray(0)
        }

        val n = minOf(got / 2, decodedSamples.size)
        for (i in 0 until n) {
            val lo = pcm16Bytes[i * 2].toInt() and 0xFF
            val hi = pcm16Bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt()
            decodedSamples[i] = s / 32768f
        }

        if (buffer.remaining <= 0) {
            isPlaying = false
        }

        // 返回一份拷贝 —— Swift 侧拿到的数组要活过这一次调用。
        return decodedSamples.copyOf(n)
    }

    /** 结束回放。 */
    fun stopReplay() {
        buffer.finish()
        isPlaying = false
    }

    /** 环形缓冲里有多少字节（诊断用）。 */
    fun recordedBytes(): Int = recorder.availableBytes()

    /** 清空录音缓冲。 */
    fun clear() {
        recorder.clear()
    }

    /**
     * 给一段 PCM16 加增益（原地）。
     *
     * 返听音量要能到 200%，而系统的音量上限是 1.0 ——
     * 超出的部分只能靠软件增益补。
     */
    fun applyGain(bytes: ByteArray, count: Int, gain: Float) {
        applyPcm16Gain(bytes, count, gain)
    }
}
