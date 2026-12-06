package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile

/**
 * 回放时间轴：把「回放流的帧位置」「墙钟时间」「AudioTrack 已呈现帧位置」三者换算。
 *
 * ## 它要解决的 bug
 *
 * 回放时频谱图/F0 曲线比耳朵听到的内容**超前约 390 ms**（蓝牙 A2DP 实测
 * 378–410 ms 的输出延迟）。原因是用错了进度基准：
 *
 * ```
 * val elapsedNs = System.nanoTime() - replayStartNs
 * val target = elapsedNs * activeRate / 1_000_000_000L   // ← 墙钟
 * ```
 *
 * 墙钟推进的是「**写进 AudioTrack** 的进度」，不是「**播出去**的进度」。
 * AudioTrack 自己的缓冲 + 设备输出延迟全都没算进去。
 *
 * ## 对齐契约（这个 App 的规矩）
 *
 * > **回放期间写入历史的帧，它的时间戳是「这一帧被听到的墙钟时间」**，
 * > 而不是「这一帧被写进 AudioTrack 的时间」。
 *
 * 于是：
 *
 * - **频谱图的右边缘（最新一列）= 此刻正在听到的那一帧** ——
 *   频谱图**不需要**额外的偏移补偿；
 * - **F0 曲线沿用现有的 `- offsetMs` 逻辑**，但**回放期间 `autoOffsetMs` 必须是 0**
 *   （否则会重复补偿：曲线已经按「可听时间」打戳，再减一次输出延迟就又超前了）；
 * - **实时（不录回放）模式的行为完全不变** —— 这个类只在回放分支里用。
 *
 * ## 实现：锚在「已呈现帧位置」上
 *
 * AudioTrack 的 [android.media.AudioTimestamp.framePosition] 是
 * **已经呈现（rendered）到输出设备**的帧数 —— 设备延迟已经被它算进去了。
 *
 * 本类维护三个量：
 *
 * | 量 | 含义 |
 * |---|---|
 * | `originPosition` | 回放流第 0 帧在通道里的位置（写位置） |
 * | `samplePosition` / `sampleNs` | 最近一次采样：已呈现帧位置 + 那一刻的墙钟 |
 *
 * 换算：
 *
 * ```
 * 已经听到第几帧 = samplePosition - originPosition
 * 第 k 帧的可听时刻 = sampleNs - (samplePosition - originPosition - k) · 1e9/rate
 * ```
 *
 * 第二个式子就是「把墙钟倒推回去」：呈现位置每前进一帧是 1/rate 秒，
 * 所以第 k 帧（比当前呈现的位置落后 `samplePosition - originPosition - k` 帧）
 * 是在那么久**之前**被听到的。
 *
 * ## 为什么不含 Android 依赖
 *
 * 这里的换算是这个 App 里最容易算错、又最难在真机上验证的一段。
 * 抽成纯 Kotlin 之后可以直接写单元测试：
 * 把墙钟往前拨 390 ms，消费进度**不许**跟着多走 390 ms。
 */
class ReplayTimeline(
    /** 回放流的采样率（Hz）。 */
    sampleRate: Int,
) {

    /**
     * 回放流的采样率（Hz）。
     *
     * 引擎的采集速率是启动时定下来的（`activeRate`），
     * 所以这里做成可写 —— 引擎在 `tryStart()` 里同步一次。
     */
    @Volatile
    var sampleRate: Int = sampleRate

    /** 一帧的时长（纳秒）。 */
    private val frameNs: Long get() = 1_000_000_000L / sampleRate

    /**
     * 回放流第 0 帧在通道里的位置。
     *
     * −1 = 还没开始（回放线程还没写出第一个块）。
     */
    @Volatile
    private var originPosition: Long = -1L

    /** 回放开始的墙钟时间（降级路径用）。 */
    @Volatile
    private var startNs: Long = 0L

    /** 最近一次采样的已呈现帧位置。 */
    @Volatile
    private var samplePosition: Long = 0L

    /** 最近一次采样的墙钟时间。 */
    @Volatile
    private var sampleNs: Long = 0L

    /** 有没有拿到过采样。 */
    @Volatile
    private var hasSample: Boolean = false

    /** 32 位无符号计数器的模（`getPlaybackHeadPosition()` 会回绕）。 */
    private val u32Mod: Long = 0x1_0000_0000L

    // ---------------------------------------------------------------- 锚点

    /**
     * 开始一次回放。
     *
     * @param originPosition 回放流第 0 帧在通道里的位置（写位置）。
     *   由**回放线程**在写出第一个块之前记下来 —— 它才知道真正的起点，
     *   引擎的 `startReplay()` 那一刻可能还有实时返听的尾巴在通道里。
     * @param nowNs 回放开始的墙钟时间（降级路径的基准）。
     */
    fun begin(originPosition: Long, nowNs: Long) {
        this.originPosition = originPosition
        this.startNs = nowNs
        this.hasSample = false
        this.samplePosition = originPosition
        this.sampleNs = nowNs
    }

    /** 结束回放，清掉锚点。 */
    fun reset() {
        originPosition = -1L
        startNs = 0L
        hasSample = false
        samplePosition = 0L
        sampleNs = 0L
    }

    /** 有没有锚定（回放帧 0 的位置已知）。 */
    val isAnchored: Boolean get() = originPosition >= 0L

    /**
     * 喂一次「已呈现帧位置 + 墙钟时间」的采样。
     *
     * @param presentedPosition AudioTrack 已呈现的帧位置。
     *   [android.media.AudioTimestamp.framePosition] 是 64 位、不回绕；
     *   `getPlaybackHeadPosition()` 是 32 位、**会回绕** —— 两种都支持。
     * @param nanoTime 那个位置对应的墙钟时间。
     */
    fun onSample(presentedPosition: Long, nanoTime: Long) {
        samplePosition = presentedPosition
        sampleNs = nanoTime
        hasSample = true
    }

    // ---------------------------------------------------------------- 换算

    /**
     * 已经听到回放流的第几帧了。
     *
     * **这是消费进度的唯一依据** —— 它跟着「已呈现帧位置」走，
     * 所以设备输出延迟（蓝牙 390 ms）会自动被算进去：
     * 声音还没送到耳朵，呈现位置就没往前挪，分析也就不会往前走。
     *
     * @return 回放流偏移；0 表示「还没听到任何一帧」。
     */
    fun framesHeard(): Long {
        val origin = originPosition
        if (origin < 0L) return 0L
        if (!hasSample) return 0L
        return frameDelta(samplePosition, origin, sampleNs - startNs)
    }

    /**
     * 回放流第 [frameOffset] 帧的**可听时刻**（墙钟纳秒）。
     *
     * @param frameOffset 回放流偏移（0 = 回放的第一帧）。
     */
    fun audibleTimeNs(frameOffset: Long): Long {
        val origin = originPosition
        if (origin < 0L) return startNs
        if (!hasSample) {
            // 降级：还没有位置信息 → 按墙钟线性外推（旧的、错的做法）。
            return startNs + frameOffset * frameNs
        }
        // 呈现位置每前进一帧是 1/rate 秒，
        // 所以「比现在早 heard-k 帧」的那一帧是在那么久之前被听到的。
        val heard = frameDelta(samplePosition, origin, sampleNs - startNs)
        val behind = heard - frameOffset
        return sampleNs - behind * frameNs
    }

    /**
     * 消费到第 [consumedFrames] 帧之后的那一刻（墙钟纳秒）。
     *
     * 这是**块末尾**的时刻 —— 分析块的时间戳基准
     * （和旧代码 `replayStartNs + consumed * 1e9/rate` 同一个口径：
     * 「这一块的末尾是什么时候被听到的」）。
     */
    fun consumedTimeNs(consumedFrames: Long): Long {
        if (consumedFrames <= 0L) return audibleTimeNs(0L)
        return audibleTimeNs(consumedFrames - 1) + frameNs
    }

    /**
     * 降级路径：**只按墙钟**算听到第几帧。
     *
     * 只有在完全拿不到位置信息时才会用到（连 `getPlaybackHeadPosition()`
     * 都没有的设备）。它就是旧的行为 —— 已知会超前，所以只是兜底。
     */
    fun framesHeardByClock(nowNs: Long): Long {
        if (originPosition < 0L) return 0L
        val elapsed = nowNs - startNs
        if (elapsed <= 0L) return 0L
        return elapsed * sampleRate / 1_000_000_000L
    }

    /**
     * 两个「已呈现帧位置」之间的差值（帧）。
     *
     * ## 回绕
     *
     * `getPlaybackHeadPosition()` 是 32 位计数器，播久了会回绕
     * （2³² 帧 @ 48 kHz ≈ 24.9 小时）。直接相减会得到一个巨大的负数。
     *
     * ## 负偏移
     *
     * 通道被 `stop()` / `flush()` 之后位置会**倒退**。
     * 这时不能按回绕硬加 2³²（那是 24.9 小时的假进度），
     * 所以用**墙钟时间**来分辨：回绕解释必须和经过的时间对得上，
     * 否则就是通道被重置了 → 一律夹到 0（宁可少消费，不可乱消费）。
     */
    private fun frameDelta(current: Long, anchor: Long, elapsedNs: Long): Long {
        val d = current - anchor
        if (d >= 0L) return d
        // 32 位计数器的回绕
        if (current in 0 until u32Mod && anchor in 0 until u32Mod) {
            val wrapped = (current - anchor) and (u32Mod - 1L)
            // 回绕解释要和墙钟对得上：这段时间里最多只能播 elapsedFrames 帧。
            val elapsedFrames = elapsedNs * sampleRate / 1_000_000_000L
            if (wrapped <= elapsedFrames + sampleRate) return wrapped
        }
        return 0L
    }
}
