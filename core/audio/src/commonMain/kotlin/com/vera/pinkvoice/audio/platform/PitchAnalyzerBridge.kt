package com.vera.pinkvoice.audio.platform

import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.PitchHistory
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.PitchPipeline
import com.vera.pinkvoice.audio.NoiseGate
import com.vera.pinkvoice.audio.PitchStats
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

    /**
     * 输入缓冲（Swift 侧复用，避免每次分配）。
     *
     * ## 为什么不是 `captureRate / 4`（= 12000）
     *
     * 那个数字比分析缓冲（2000 帧 @16 kHz）大 6 倍 ——
     * 一次提交超过 6000 个采集样本就会**静默丢掉**多出来的分析样本
     * （见 `PitchPipeline.analysisCapacity`）。
     *
     * 按「刚好喂满分析缓冲」定容量，契约闭合。
     */
    private val input: FloatArray = FloatArray(PitchPipeline.analysisCapacity(captureRate, analysisRate))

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

    /** 精确帧率（62.5）—— 画曲线算点数要用这个，别用上面那个 Int。 */
    val frameRateHz: Double get() = pipeline.framesPerSecondExact

    /**
     * 分析支路的固有延迟（**采集域**采样数）。
     *
     * = FIR 群延迟 + 抽头相位延迟 + YIN 窗口滞后
     * = 63 + 3×758 = 2337 @48 kHz ≈ **48.7 ms**。
     *
     * ## 为什么 Swift 侧要减掉它
     *
     * 分析不是即时的：一块采集数据进来，
     * 要过 FIR 抽取、再等 YIN 攒够一个窗口，才出结果。
     * 这段时间里**声音已经过去了 48.7 ms**。
     *
     * 落库时如果不减，曲线上的时间戳就比真实声音晚这么多 ——
     * 练音准时「嘴张开」和「曲线动起来」对不上，
     * 唱得越准越觉得慢半拍。
     *
     * Android 那边一直减（`VoiceEngine.captureLoop`：
     * `analysedFrame = totalRead - analysisDelayInputSamples`），
     * iOS 之前**没减** —— 这就是真机上「滞后感」的来源。
     */
    val analysisDelayInputSamples: Int get() = pipeline.analysisDelayInputSamples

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
     * 挂起音高分析（**冻结曲线**）。
     *
     * ## 为什么需要
     *
     * App 自己播出来的声音会被麦克风收回去 —— 播钢琴参考音时，
     * 曲线上会出现钢琴的音高轨迹，而不是用户自己的声音。
     * 那段轨迹还会和用户的音混在一起，分不清哪段是谁唱的。
     *
     * 挂起期间检测器照跑，但**不写历史**：
     * - 画面的时间基准是 `history.latestTimeNs`，不写数据它就不动 → 曲线冻结；
     * - 恢复时不会有滞后（不会突然跳一大段）。
     *
     * 和 Android 那边同名性质（`VoiceEngine.analysisSuspended`）。
     *
     * ## 为什么是 `@Volatile`
     *
     * 它在**主线程**写、在**采集线程**读（`process` 是采集回调里调的）。
     * 不加 volatile 的话，采集线程可能一直看着旧值 ——
     * 表现是「弹了琴，曲线还在跳」。
     */
    @Volatile
    var suspended: Boolean = false

    /**
     * 处理一块采集数据。
     *
     * @param count 有效样本数（不超过 [inputCapacity]）
     * @param timeNs 这一块**最后一个样本**的采集时刻（纳秒）
     */
    fun process(count: Int, timeNs: Long) {
        val n = count.coerceIn(0, input.size)
        if (n <= 0) return
        pipeline.process(input, n, timeNs, suspended)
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

    /**
     * 只重置分析流水线、保留音高历史。
     *
     * 回放结束恢复实时采集时用；曲线要继续显示回放时的冻结快照，
     * 不能把 history 清空。
     */
    fun resetStreaming() {
        pipeline.resetStreaming()
        cachedStats = null
    }

    // ---------------------------------------------------------------- 读数

    /**
     * 最新一条**跟踪后**的采样。
     *
     * ## 为什么读数要走这里，而不是 `pipeline.lastHz`
     *
     * `lastHz` 是**原始 YIN 帧**，而历史环里存的是
     * **过了 [PitchTracker] 的值**（`PitchHistory.add` 里 `tracker.accept(...)`）。
     *
     * 也就是说：**曲线画的是跟踪后的值，读数卡显示的是原始值** ——
     * 同一次换音，大音名会比曲线先跳；单帧八度误判时，
     * 曲线被跟踪器吃掉、读数却会闪一下八度（marker 圆点瞬间离开曲线）。
     *
     * Android 那边读数是 `history.sampleAt(endNs)`（跟踪后的），
     * 所以「同一个声音，两端读数应该一样」这条底线，
     * iOS 之前是破的。
     */
    fun currentSample(): PitchHistory.PitchSample? =
        pipeline.history.sampleAt(pipeline.history.latestTimeNs)

    /** 当前检出的频率（Hz，跟踪后）。0 = 没检出。 */
    fun currentHz(): Double = currentSample()?.hz?.toDouble() ?: 0.0

    /** 当前帧的清晰度（0..1）。 */
    fun currentClarity(): Double =
        currentSample()?.clarity?.toDouble() ?: pipeline.lastClarity.toDouble()

    /** 当前帧的 RMS（原始值 —— RMS 本来就不进跟踪器）。 */
    fun currentRms(): Double = pipeline.lastRms.toDouble()

    /**
     * 当前音名（比如「E3」）。
     *
     * 没检出音高时返回空串 —— 界面上显示「—」。
     */
    fun currentNoteName(): String {
        val hz = currentHz()
        if (hz <= 0.0) return ""
        return PitchMath.hzToNoteName(hz)
    }

    /**
     * 当前音高相对**标称音**的偏差（音分，cent）。
     *
     * 正 = 偏高，负 = 偏低。界面上那个「音分指针表」用的就是它。
     */
    fun currentCents(): Double {
        val hz = currentHz()
        if (hz <= 0.0) return 0.0
        val midi = PitchMath.hzToMidi(hz)
        return (midi - midi.roundToInt()) * 100.0
    }

    /**
     * 这一帧算不算「有声」。
     *
     * 和曲线、和统计用的是**同一个判据**（[PitchStats.VOICED_CLARITY]）——
     * 之前 iOS 只看 `hz > 0`，于是噪声帧会在读数卡上显示一个具体音名，
     * 而曲线在同一时刻是断的（自相矛盾，也和 Android 不一致）。
     */
    fun currentIsVoiced(): Boolean {
        val s = currentSample() ?: return false
        // 带电平门限：环境底噪（-68 dBFS 的 100 Hz 嗡嗡声）不算有声。
        return PitchStats.isAudible(s.hz, s.clarity, s.rms)
    }

    /**
     * 中性区的下界（Hz，含）。以下仍是男声参考区。
     *
     * 界面用它给「大音名」和「平均音高」上色 ——
     * 必须和曲线上色带的边界是**同一个数**，
     * 不然读数是灰色、曲线画在蓝色那边。
     */
    val transitionBandStartHz: Double get() = VoiceBands.TRANSITION_START_HZ

    /**
     * 女声区的下界（Hz，含）。以下到中性区下界之间是中性区。
     *
     * 和 [transitionBandStartHz] 一起构成三段参考区；
     * 两个数字都取自共享核心，Android 与 iOS 不会各算各的。
     */
    val femaleBandStartHz: Double get() = VoiceBands.FEMALE_START_HZ

    /**
     * 背景渐变的可见下界（Hz）。= 160。
     *
     * 比判定边界 165 各外扩 5 Hz；只影响曲线上背景色带的渐变范围，
     * 不影响音名颜色 / AI 摘要的判定。
     */
    val transitionGradientStartHz: Double get() = VoiceBands.TRANSITION_GRADIENT_START_HZ

    /** 背景渐变的可见上界（Hz）。= 190。 */
    val transitionGradientEndHz: Double get() = VoiceBands.TRANSITION_GRADIENT_END_HZ

    /**
     * 「有声」的清晰度阈值。
     *
     * 曲线断线、读数门控、窗口统计**必须用同一个数** ——
     * 之前 UI 里各自写死 `0.3`（两端一共 5 处），
     * 核心改阈值时它们不会跟着变，就会出现「曲线断了但读数还有值」。
     */
    val voicedClarity: Double get() = PitchStats.VOICED_CLARITY.toDouble()

    /** 「有声」的最低电平（RMS）。曲线画线也要用同一个门限。 */
    val voicedMinRms: Double get() = PitchStats.MIN_VOICED_RMS.toDouble()

    /**
     * 默认降噪强度（0..1）= -50 dBFS 对应的档位。
     *
     * 两端共用这一个数（详见 `NoiseGate.DEFAULT_THRESHOLD_DB` 的说明）——
     * 之前 iOS 默认 0（完全旁路）、Android 默认 0.44，同一个 App 两套听感。
     */
    val defaultNoiseLevel: Double get() = NoiseGate.DEFAULT_LEVEL.toDouble()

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
    private var cachedStatsAtNs: Long = 0L

    /** 读数统计的最小重算间隔（纳秒）—— 10 Hz。 */
    private companion object {
        const val STATS_MIN_INTERVAL_NS = 100_000_000L
    }

    /** 窗口统计（同一帧内只算一次）。 */
    private fun stats(): PitchHistory.WindowStats {
        val s = windowStartNs()
        val e = windowEndNs()
        val cached = cachedStats
        if (cached != null && s == cachedStartNs && e == cachedEndNs) return cached

        // **不要每次刷新都重算。**
        //
        // `statsIn` 要扫 600 多条记录、再做 3 次堆排序，
        // 而且是**持着历史的锁**做的 ——
        // 主线程算一次，采集线程就得等它算完才能落库。
        // 真机上表现出来是「偶尔一声咔哒」和曲线掉一段。
        //
        // 读数（平均音高、中位数、音域……）变化很慢，
        // 曲线是 30 Hz，**读数 10 Hz 完全够**。
        val now = e
        if (cached != null && now - cachedStatsAtNs < STATS_MIN_INTERVAL_NS) {
            return cached
        }

        val fresh = pipeline.history.statsIn(s, e)
        cachedStats = fresh
        cachedStartNs = s
        cachedEndNs = e
        cachedStatsAtNs = now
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
        // **复用缓冲**。
        //
        // 原来每次调用都新建 `LongArray(n)` + 3 × `FloatArray(n)`
        // （n ≈ 633 → 10 KB），界面每秒刷 30 次 → **每秒 300 KB 垃圾**，
        // 全在主线程上，iOS 会周期性 GC → 掉帧。
        //
        // `copyRange` 拿 `outTime.size` 当上限，
        // 所以缓冲必须**正好是 n**（窗口大小变了就重建）。
        if (curveTime.size != n) {
            curveTime = LongArray(n)
            curveHz = FloatArray(n)
            curveClarity = FloatArray(n)
            curveRms = FloatArray(n)
        }
        val count = pipeline.history.copyRange(
            windowStartNs(),
            windowEndNs(),
            curveTime,
            curveHz,
            curveClarity,
            curveRms,
        )
        for (i in 0 until count) {
            listener.onPoint(
                curveTime[i],
                curveHz[i].toDouble(),
                curveClarity[i].toDouble(),
                curveRms[i].toDouble(),
            )
        }
        return count
    }

    // readCurve 的复用缓冲（只在主线程用）。
    private var curveTime = LongArray(0)
    private var curveHz = FloatArray(0)
    private var curveClarity = FloatArray(0)
    private var curveRms = FloatArray(0)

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
