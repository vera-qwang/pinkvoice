package com.vera.pinkvoice.audio.platform

import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.PitchHistory
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.PitchPipeline
import com.vera.pinkvoice.audio.VoiceBands
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

/**
 * iOS（Swift）侧的**音高分析器门面**。
 *
 * ## 为什么要有这一层
 *
 * Kotlin/Native 导出到 Swift 时，有些类型用起来很别扭：
 *
 * - `FloatArray` → `KotlinFloatArray`（不是 Swift 的 `[Float]`）；
 * - `List<T>` → `KotlinMutableList`；
 * - `data class` → 变成一个类，字段访问方式也不一样。
 *
 * 所以这里包一层，**只暴露 Swift 友好的简单类型**：
 * `Int` / `Double` / `String` / `Boolean` / 回调。
 *
 * ## 它不含什么
 *
 * - **采集与播放**：那是 Swift 那边的事（AVAudioEngine）。
 * - **算法**：全部在 [PitchPipeline] 里 —— 和 Android 共用同一份实现。
 *
 * 这一层只做「翻译」，不做任何计算决策。
 */
class PitchAnalyzerBridge(
    /** 采集速率（Hz）。iOS 那边用 48000。 */
    captureRate: Int = 48000,
    /** 分析速率（Hz）。 */
    analysisRate: Int = 16000,
) {

    /**
     * 曲线数据的回调。
     *
     * ## 为什么是**接口**而不是函数类型
     *
     * Kotlin 的函数类型（`(Long, Double) -> Unit`）导出到 ObjC/Swift 时，
     * 参数会变成**装箱**的 Kotlin 类型（`KotlinLong`、`KotlinDouble`）——
     * Swift 那边拿到的是 `KotlinLong`，用起来很别扭
     * （要 `.int64Value` 再转一下）。
     *
     * 而 Kotlin 的**接口**导出到 ObjC 是 protocol，方法参数**保持基本类型** ——
     * Swift 侧直接就是 `Int64` / `Double`。
     *
     * 所以凡是跨语言要用的回调，都定义成接口。
     */
    fun interface CurveListener {
        /**
         * 一个曲线点。
         *
         * @param timeNs 时间戳（纳秒）
         * @param hz 频率（Hz）。0 = 这一帧没检出音高。
         */
        fun onPoint(timeNs: Long, hz: Double, clarity: Double, rms: Double)
    }

    /**
     * 分析域数据（16 kHz）的回调。
     *
     * 见 [CurveListener] 的说明 —— 用接口是为了让 Swift 侧拿到基本类型。
     */
    fun interface AnalysisListener {
        /**
         * 一块分析域数据。
         *
         * @param samples 16 kHz 的样本（**复用同一个缓冲** —— 要用就立刻拷走）
         * @param count 有效样本数
         */
        fun onSamples(samples: FloatArray, count: Int)
    }

    private val pipeline = PitchPipeline(captureRate = captureRate, analysisRate = analysisRate)

    /** 输入缓冲（Swift 侧复用，避免每次分配）。 */
    private val input: FloatArray = FloatArray(captureRate / 4)

    /** 曲线的采样点数（Swift 侧画曲线用）。 */
    var curvePoints: Int = 640
        set(value) {
            // 上限 4096 = 历史缓冲的容量。
            // 30 秒窗口需要 62.5 × 30 ≈ 1875 个点，1024 装不下 ——
            // 装不下的话曲线只覆盖窗口的一部分。
            field = value.coerceIn(16, 4096)
        }

    /**
     * 每秒产生多少帧音高（YIN 的帧率，约 62.5）。
     *
     * Swift 侧用它算「这个窗口需要多少个曲线点」：
     * `curvePoints = framesPerSecond * windowSeconds + 余量`。
     */
    val framesPerSecond: Int get() = pipeline.framesPerSecond

    /** 当前显示窗口（秒）。 */
    var windowSeconds: Int = AnalysisTiming.DEFAULT_DISPLAY_SECONDS
        set(value) {
            field = value.coerceIn(1, AnalysisTiming.MAX_DISPLAY_SECONDS)
        }

    /**
     * 输入缓冲的容量（Swift 侧照这个尺寸建缓冲）。
     *
     * 一次能塞进来的样本数上限。
     */
    val inputCapacity: Int get() = input.size

    /**
     * 拿输入缓冲（Swift 侧往里写样本）。
     *
     * **返回的是同一个对象** —— Swift 侧应该缓存住，不要每次调用都重新取。
     */
    fun inputBuffer(): FloatArray = input

    /**
     * 把采集到的样本灌进来（Swift 侧一次调用搞定）。
     *
     * ## 为什么不给「Swift 自己往数组里写」的方案
     *
     * Kotlin 的 `FloatArray` 在 Swift 里是 `KotlinFloatArray`，
     * 写起来是 `buffer.set(index: Int, value: Float)` ——
     * 能用，但每写一个样本要过一遍 ObjC 桥，2048 个样本就是 2048 次。
     *
     * 所以给一个**批量**方法：Swift 侧把 `[Float]` 整块传进来，
     * 一次跨语言调用搞定。
     *
     * @param samples 采集速率下的单声道样本
     * @param count 有效样本数（不超过 [inputCapacity]）
     * @param timeNs 这一块**最后一个样本**的采集时刻（纳秒）
     */
    fun submit(samples: FloatArray, count: Int, timeNs: Long) {
        val n = count.coerceIn(0, input.size)
        if (n <= 0) return
        samples.copyInto(input, 0, 0, n)
        process(n, timeNs)
    }

    /**
     * 每一块**分析域数据**（16 kHz）的回调。
     *
     * ## 谁需要它
     *
     * AI 实时语音的上行音频要 16 kHz PCM16 ——
     * 而这正好就是抽取之后的那份数据。
     *
     * 所以 AI 那边不用自己再抽一次：
     * **同一份信号**既用来分析，也用来上传。
     * 这样「AI 听到的」和「App 分析的」必然是同一段声音。
     *
     * - Parameters:
     *   - samples: 分析域样本（16 kHz，**复用同一个缓冲** ——
     *     回调里要用就立刻拷走）
     *   - count: 有效样本数
     */
    /**
     * 处理一块采集数据。
     *
     * @param count 有效样本数（不超过 [inputCapacity]）
     * @param timeNs 这一块**最后一个样本**的采集时刻（纳秒）
     */
    fun process(count: Int, timeNs: Long) {
        val n = count.coerceIn(0, input.size)
        if (n <= 0) return
        pipeline.process(input, n, timeNs)
    }

    /**
     * 把「分析域数据」的回调接到共享流水线上。
     *
     * 单独一个方法而不是属性 —— 因为 Swift 侧要传一个带两个参数的闭包，
     * Kotlin 的函数类型在 Swift 里是 `(KotlinFloatArray, KotlinInt) -> Void`，
     * 用属性赋值反而绕。
     */
    fun setAnalysisSamplesListener(listener: AnalysisListener?) {
        pipeline.onAnalysisSamples = listener?.let { l ->
            { samples: FloatArray, count: Int -> l.onSamples(samples, count) }
        }
    }

    /** 清空（停止监听时调用，避免上一段的残留影响下一段）。 */
    fun reset() {
        pipeline.reset()
        cachedStats = null
    }

    // ---------------------------------------------------------------- 读数

    /** 当前检出的频率（Hz）。0 = 没检出。 */
    fun currentHz(): Double = pipeline.lastHz.toDouble()

    /** 当前帧的清晰度（0..1）。 */
    fun currentClarity(): Double = pipeline.lastClarity.toDouble()

    /** 当前帧的 RMS。 */
    fun currentRms(): Double = pipeline.lastRms.toDouble()

    /**
     * 当前音名（比如「E3」）。
     *
     * 没检出音高时返回空串 —— 界面上显示「—」。
     */
    fun currentNoteName(): String {
        val hz = pipeline.lastHz
        if (hz <= 0f) return ""
        return PitchMath.hzToNoteName(hz.toDouble())
    }

    /**
     * 当前音高相对**标称音**的偏差（音分，cent）。
     *
     * 正 = 偏高，负 = 偏低。界面上那个「音分指针表」用的就是它。
     */
    fun currentCents(): Double {
        val hz = pipeline.lastHz
        if (hz <= 0f) return 0.0
        val midi = PitchMath.hzToMidi(hz.toDouble())
        return (midi - midi.roundToInt()) * 100.0
    }

    /**
     * 男女声分界线（Hz）。= E3。
     *
     * 界面用它给「大音名」和「平均音高」上色 ——
     * 必须和曲线上色带的边界是**同一个数**，
     * 不然读数说粉色、曲线画在蓝色那边。
     */
    val femaleBandBoundaryHz: Double get() = VoiceBands.BOUNDARY_HZ

    /**
     * 频率 → 音名（比如 220 Hz → 「A3」）。
     *
     * `currentNoteName()` 只给「当前」那一帧；平均音高也要音名，
     * 所以单独开一个通用方法。
     */
    fun noteName(hz: Double): String =
        if (hz <= 0.0) "" else PitchMath.hzToNoteName(hz)

    /** 曲线上的**最新**一条（跟踪 + 平滑之后的值）。 */
    fun latestHz(): Double {
        val s = pipeline.history.sampleAt(pipeline.history.latestTimeNs)
        return s?.hz?.toDouble() ?: 0.0
    }

    // ---------------------------------------------------------------- 统计

    /**
     * 窗口统计的缓存。
     *
     * ## 为什么要有缓存
     *
     * Swift 侧一次刷新要问好几个数（平均音高、中位音高、音域、响度……），
     * 每个数都重新扫一遍环形缓冲的话，同一帧里会扫好几遍 ——
     * 而 `statsIn` 现在还要额外做两次排序（分位数 + 环境响度中位数）。
     *
     * 窗口的起止时刻在一帧之内是不变的（`latestTimeNs` 只在采集线程里前进），
     * 所以按 (起点, 终点) 缓存一次就够：同一帧里的所有查询都命中同一份结果。
     */
    private var cachedStats: PitchHistory.WindowStats? = null
    private var cachedStartNs: Long = 0L
    private var cachedEndNs: Long = 0L

    /** 窗口统计（同一帧内只算一次）。 */
    private fun stats(): PitchHistory.WindowStats {
        val s = windowStartNs()
        val e = windowEndNs()
        val cached = cachedStats
        if (cached != null && s == cachedStartNs && e == cachedEndNs) return cached
        val fresh = pipeline.history.statsIn(s, e)
        cachedStats = fresh
        cachedStartNs = s
        cachedEndNs = e
        return fresh
    }

    /** 窗口内的平均音高（Hz）。没有有声帧时返回 0。 */
    fun averageHz(): Double = stats().avgHz?.toDouble() ?: 0.0

    /** 窗口内的**中位**音高（Hz）。没有有声帧时返回 0。 */
    fun medianHz(): Double = stats().medianHz?.toDouble() ?: 0.0

    /** 窗口内音高的 5 百分位（Hz）。没有有声帧时返回 0。 */
    fun p5Hz(): Double = stats().p5Hz?.toDouble() ?: 0.0

    /** 窗口内音高的 95 百分位（Hz）。没有有声帧时返回 0。 */
    fun p95Hz(): Double = stats().p95Hz?.toDouble() ?: 0.0

    /** 窗口内的音域（P95 − P5，Hz）。没有有声帧时返回 0。 */
    fun rangeHz(): Double = stats().rangeHz?.toDouble() ?: 0.0

    /** 窗口内的平均响度（RMS）。 */
    fun averageRms(): Double = stats().avgRms.toDouble()

    /** 窗口内的峰值响度（RMS）。 */
    fun peakRms(): Double = stats().peakRms.toDouble()

    /** 窗口内的**环境响度**（RMS）—— 用户没出声时房间有多吵。 */
    fun ambientRms(): Double = stats().ambientRms.toDouble()

    /**
     * 窗口内的**响度范围**（dB）= 有声帧的 P95 / P5 比值。
     *
     * 没有有声帧（或不足 2 帧）时返回 0 —— 界面显示「—」。
     */
    fun loudnessRangeDb(): Double = stats().loudnessRangeDb?.toDouble() ?: 0.0

    /** 窗口内有声帧占比（0..1）。 */
    fun voicedRatio(): Double = stats().voicedRatio.toDouble()

    // ---------------------------------------------------------------- 曲线

    /**
     * 把窗口内的曲线数据**逐点回调**出去。
     *
     * ## 为什么是回调而不是返回数组
     *
     * Kotlin 的 `FloatArray` 在 Swift 里是 `KotlinFloatArray`，
     * 用起来很别扭（要 `set(index:value:)` 一个一个填）。
     * 回调是 Swift 最顺手的形态：直接闭包。
     *
     * ## 为什么参数都是基本类型
     *
     * 回调的参数如果是 `KotlinFloat`（装箱的 `Float`），
     * Swift 侧拿到的是 `KotlinFloat?`（可空，因为装箱）——
     * 用起来很别扭。**改成 `Double` 之后 Swift 侧就是普通的 `Double`**。
     *
     * @param listener (时间戳 ns, 频率 Hz, 清晰度, RMS) → Void
     * @return 实际回调了多少个点
     */
    fun readCurve(listener: CurveListener): Int {
        val n = curvePoints
        val outTime = LongArray(n)
        val outHz = FloatArray(n)
        val outClarity = FloatArray(n)
        val outRms = FloatArray(n)
        val count = pipeline.history.copyRange(
            windowStartNs(),
            windowEndNs(),
            outTime,
            outHz,
            outClarity,
            outRms,
        )
        for (i in 0 until count) {
            listener.onPoint(
                outTime[i],
                outHz[i].toDouble(),
                outClarity[i].toDouble(),
                outRms[i].toDouble(),
            )
        }
        return count
    }

    /** 窗口的起点（纳秒）。 */
    fun windowStartNs(): Long =
        pipeline.history.latestTimeNs - windowSeconds * 1_000_000_000L

    /** 窗口的终点（纳秒）—— 就是「现在」。 */
    fun windowEndNs(): Long = pipeline.history.latestTimeNs

    /** 曲线的最新时刻（纳秒）。 */
    fun latestTimeNs(): Long = pipeline.history.latestTimeNs

    /** 历史缓冲里的记录数（诊断用）。 */
    fun historyCount(): Int = pipeline.history.dump().size

    /** 直接拿到底层历史（Swift 侧一般用不到）。 */
    fun history(): PitchHistory = pipeline.history
}
