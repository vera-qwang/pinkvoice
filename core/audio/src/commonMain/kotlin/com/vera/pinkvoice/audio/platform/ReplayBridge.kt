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
     * 上一次 [beginReplay] 取出的音频快照。
     *
     * 重复回放时直接复用这一份，而不是再从录音环取“最新 N 秒”——
     * 否则两次回放之间新录进录音环的静音会把声音和曲线错开。
     */
    private var lastSnapshot: ByteArray? = null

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
        val total = minOf(count, samples.size)
        val chunkCapacity = bytes.size / 2
        var offset = 0

        // `pcm16Bytes` 只是编码暂存区，不是单次录制的上限。
        // 一块超过它时继续循环，把剩下的帧也送进 30 秒环形队列。
        while (offset < total) {
            val n = minOf(total - offset, chunkCapacity)
            for (i in 0 until n) {
                val v = (samples[offset + i].coerceIn(-1f, 1f) * 32767f).toInt()
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            recorder.write(bytes, 0, n * 2)
            offset += n
        }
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
        // ⚠️ **必须夹到窗口大小**（Android 那边也是 `coerceAtMost(windowBytes)`）——
        // 录音环能存 30 秒，比窗口长得多；
        // 不夹的话 `size - available` 会是负数 → 拷贝越界 → 崩。
        val available = recorder.availableBytes().coerceAtMost(want)
        if (available <= 0) return 0

        // **补满整个窗口**（录音不够长时，前面补静音）——
        // 跟 Android 的 `snapshotRecent(data, windowBytes - available, available)`
        // 同一套做法。
        //
        // ## 为什么
        //
        // 回放的**游标是从窗口最左端扫到最右端**的（Android 那样，
        // iOS 现在也是）。如果音频只占窗口的后半段，
        // 游标扫过前半段时**还没有声音** —— 游标和声音对不上。
        //
        // 补静音之后：游标 0% 对应窗口最左端（此刻是静音），
        // 音频开始的地方正好对上录音实际开始的地方。
        val size = want
        val snapshot = ByteArray(size)
        val got = recorder.snapshotRecent(snapshot, size - available, available)
        if (got <= 0) return 0

        // 顺便量一下这段录音的**峰值** —— 回放要做响度归一化时要用。
        //
        // 为什么要量：麦克风的原始电平差别很大（安静地唱可能只有 -45 dBFS，
        // 对着手机唱能到 -12 dBFS）。固定增益要么不够响、要么爆音；
        // 按峰值归一到固定电平，任何音量唱出来回放都一样响。
        //
        // ⚠️ **只量有声音的那一段**（末尾 `available` 字节）——
        // 前面补的静音会让峰值算成 0，回放增益就没了。
        val stats = peakAndRmsOfPcm16(snapshot, available, size - available)
        snapshotPeak = stats.first
        snapshotRms = stats.second

        val start = buffer.begin(snapshot)
        if (start < 0) return 0
        lastSnapshot = snapshot
        isPlaying = true
        // 返回**整个窗口**的字节数（不是 `got`）——
        // 游标的进度是「已播帧数 / 快照总帧数」，
        // 分母必须是**真正在播的那一段**（含前面补的静音），
        // 否则游标会比声音快一大截（实测：10 秒窗口只录了 2.5 秒，
        // 游标 2.7 秒就走到头，而声音还在放前面的静音）。
        return size
    }

    /**
     * 重播上一次的同一份快照（不重新从录音环取）。
     *
     * @return 快照的字节数；0 = 还没有可取过的快照。
     */
    fun beginLastSnapshot(): Int {
        val snapshot = lastSnapshot ?: return 0
        val start = buffer.begin(snapshot)
        if (start < 0) return 0
        isPlaying = true
        return snapshot.size
    }

    /**
     * 最近一次 [beginReplay] 那份快照的峰值（0..1）。
     *
     * 0 = 没有数据 / 全是静音。Swift 侧按它算回放增益：
     * `gain = 目标峰值 / snapshotPeak`，再夹到一个合理范围。
     */
    var snapshotPeak: Float = 0f
        private set

    /**
     * 最近一次快照的 **RMS**（0..1）。
     *
     * 和 [snapshotPeak] 一起用来判断「峰值因数」（peak/RMS）：
     * 人声一般是 12~15 dB。峰值因数大的话，按峰值归一化后
     * 平均电平会很低 —— 听着就是「峰值不低但整体不够响」。
     */
    var snapshotRms: Float = 0f
        private set

    /**
     * PCM16 小端缓冲的（绝对值峰值, RMS），都归一到 0..1。
     *
     * @param buf 缓冲。
     * @param n 扫描多少个字节。
     * @param off 起始字节下标（补静音时要从真正有声音的那一段算）。
     */
    private fun peakAndRmsOfPcm16(buf: ByteArray, n: Int, off: Int = 0): Pair<Float, Float> {
        var peak = 0
        var sumSquares = 0.0
        var count = 0
        var i = off
        while (i + 1 < off + n) {
            val u = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            val v = u.toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            val f = v / 32768.0
            sumSquares += f * f
            count++
            i += 2
        }
        val rms = if (count > 0) kotlin.math.sqrt(sumSquares / count) else 0.0
        return Pair(peak / 32768f, rms.toFloat())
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

    /**
     * 导出最近 [seconds] 秒的录音（PCM16 小端）。
     *
     * 给 iOS 的 `AVAudioPlayer` 用 —— 它需要一份完整的数据而不是流式缓冲，
     * 这样回放完全脱离我们的 `AVAudioEngine` 图，
     * **不会和采集线程抢播放器的内部锁**（真机实测过那种卡死）。
     *
     * 非破坏性：录音环的内容不动。
     */
    fun exportReplayPcm16(seconds: Int): ByteArray {
        val available = recorder.availableBytes()
        val want = (seconds.coerceIn(1, 30).toLong() * sampleRate * 2L)
            .coerceAtMost(available.toLong()).toInt()
        if (want <= 2) return ByteArray(0)
        val out = ByteArray(want)
        val got = recorder.snapshotRecent(out, 0, want)
        return if (got >= want) out else out.copyOf(maxOf(got, 0))
    }

    /**
     * 把已录到的内容整体搬到另一个实例。
     *
     * ## 为什么要搬
     *
     * 重建音频引擎会换掉整个回放器（录音环随之丢掉）——
     * 真机实测：回放前重建一次，回放就变成「没有数据」。
     *
     * ## 为什么在 Kotlin 里搬
     *
     * Swift 侧要逐个 `set(index:)` 写 280 万个 float，慢到能看出卡顿；
     * 这里一次 `snapshotRecent` + 一次 `write` 就完了，
     * 而且**非破坏性**（原实例的内容还在）。
     *
     * ## 名字里的坑
     *
     * 别叫 `copyRecordingTo` —— ObjC 里以 `copy` 开头的方法属于
     * 「copy 方法家族」（带内存管理语义），Kotlin/Native 会自动加
     * `do` 前缀改名成 `doCopyRecordingTo`，Swift 侧按原名找不到。
     */
    fun transferRecordingTo(target: ReplayBridge) {
        // 回放模式切换会重建整个 AudioEngine / ReplayPlayer，但上一次的
        // 回放快照要留着供重复回放复用（曲线快照在 Swift 模型里也保留着）。
        target.lastSnapshot = lastSnapshot
        target.snapshotPeak = snapshotPeak
        target.snapshotRms = snapshotRms

        val available = recorder.availableBytes()
        if (available <= 2) return
        val snapshot = ByteArray(available)
        val got = recorder.snapshotRecent(snapshot, 0, available)
        if (got > 0) target.recorder.write(snapshot, 0, got)
    }

    /** 清空录音缓冲。 */
    fun clear() {
        recorder.clear()
        lastSnapshot = null
        snapshotPeak = 0f
        snapshotRms = 0f
    }

    /**
     * 把录音环裁到最近 [seconds] 秒。
     *
     * ## 为什么需要
     *
     * 录音环容量是 30 秒，而显示窗口（也是回放窗口）默认 10 秒。
     * 不裁的话，环里会留着**窗口以外**的旧内容 ——
     * 真机上表现为「回放听起来放了两遍」：上一次监听唱的还留在环里，
     * 这次的回放窗口把两段都包进去了。
     *
     * 裁剪之后，一条不变量成立：**回放的内容 == 曲线上显示的那一段**。
     */
    fun trimRecording(seconds: Int) {
        val available = recorder.availableBytes()
        val keep = (seconds.coerceIn(1, 30).toLong() * sampleRate * 2L)
            .coerceAtMost(available.toLong()).toInt()
        if (keep <= 2 || keep >= available) return

        val snapshot = ByteArray(keep)
        val got = recorder.snapshotRecent(snapshot, 0, keep)
        if (got <= 0) return
        recorder.clear()
        recorder.write(snapshot, 0, got)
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
