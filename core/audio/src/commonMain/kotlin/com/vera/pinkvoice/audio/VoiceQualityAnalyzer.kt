package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile

/**
 * 嗓音质量分析：共振峰 + 频谱。
 *
 * 输出的只有**测出来的量**（F1 / F2 / F3 和频谱列）。
 * 元音识别、目标区、稳态度、音色轴这些"评判"类的东西
 * 2026-11-28 已从 App 里移除（理由见 `docs/vowel-training.md` §10）——
 * 显示一个够不到的目标，比不显示更糟。
 *
 * ## 数据流
 *
 * ```
 * 16 kHz（YIN 用的那条分析支路）
 *      ↓ 重采样 11:16
 * 11 kHz  ← LPC 在这上面跑（理由见 [Resampler16kTo11k]）
 *      ↓ 550 点窗（50 ms）/ 177 点跳（16 ms）
 * 共振峰 → 跟踪 → 平滑 → 显示 / 频谱图上的 F1·F2 轨迹
 * ```
 *
 * 为什么要多一次重采样：LPC 在 11 kHz 上明显更准 ——
 * 16 kHz 时 F1 的极点会被低频倾斜撑宽、常和邻居合并，
 * 实测对某些元音**整个丢掉 F1**。
 *
 * 这套配置是**对着参照工具逐项量出来的**，不是反推出来的 ——
 * 反推（穷举扫描）出来的结论是错的，因为标定用的复刻本身有 bug。
 * 详见 `docs/vowel-training.md`。
 *
 * ## 性能
 *
 * 自相关法 10 阶 + 10 个根。每秒约 60 帧。
 * 重采样每输出样本约 15 次乘加。
 * 整体在手机上仍然很轻。
 *
 * 但**默认不开** —— 监测页（f0 曲线）不需要这些，
 * 只有训练页才打开（debug 版诊断会强制打开）。
 */
/**
 * LPC 分析速率 —— **11 kHz**，和 Praat 完全一致。
 *
 * 分析速率 = 共振峰上限的两倍，上限取 5500 Hz，所以是 11 kHz。
 *
 * 分析速率直接决定极点的 Hz 标度（极点频率 = 辐角 × fs / 2π），
 * 所以差一点点结果就差几十 Hz。
 * 实测（五段真人录音，对照真 Praat）：11 kHz + 10 阶平均误差 23 Hz，
 * 而 12 kHz + 10 阶是 471 Hz（/o/ 的 F1/F2 会合并，F2 报成 F3）。
 */
private const val LPC_RATE = AnalysisTiming.LPC_RATE

/**
 * 频谱图参数。
 *
 * 和 LPC 同一路 11 kHz 信号 —— 这样频谱和共振峰**逐帧对齐**，
 * 点落在谱上的位置就是真正的共振峰位置。
 */
private const val SPECTROGRAM_FFT_SIZE = 256
private const val SPECTROGRAM_MAX_HZ = 5000f

/** 分析域环形缓冲的秒数（够一次 20 秒对照）。 */
private const val ANALYSIS_RING_SECONDS = 25

/** 原始逐帧读数的环形缓冲容量（约 32 秒）。 */
private const val RAW_FRAME_CAPACITY = 2048

class VoiceQualityAnalyzer(
    /** 输入采样率（分析支路的速率）。 */
    private val sampleRate: Int = 16000,
) {
    /**
     * 保护本类共享状态的锁。
     *
     * 以前用 `@Synchronized`（JVM 专有，在共享核心的 commonMain 里编不过），
     * 现在换成跨平台的 [DspLock] —— 语义不变：可重入互斥锁，
     * 临界区一样短（几次数组拷贝）。
     */
    private val lock = DspLock()

    /** LPC 分析用的速率。 */
    private val lpcRate: Int = LPC_RATE

    /** 50 ms 窗 —— Praat 默认 25 ms，但 50 ms 在真人录音上更稳。 */
    private val windowSize: Int = lpcRate / 20

    /** 16 ms 跳，和 YIN 一致，方便时间对齐。 */
    private val hopSize: Int = AnalysisTiming.HOP_SAMPLES

    /** 16 kHz → 11 kHz。 */
    private val resampler = Resampler16kTo11k()

    private val lpc = LpcAnalyzer(sampleRate = lpcRate)

    /**
     * F1/F2 的中位数平滑。
     *
     * 显示、频谱轨迹都用**平滑后**的值 ——
     * 原始帧的抖动有几十 Hz，直接显示的话数字会疯狂跳，
     * 频谱图上对应的点也会忽上忽下。
     */
    private val smoother = FormantSmoother()

    /**
     * 共振峰跟踪器。
     *
     * 放在平滑**之前**：跟踪器负责压住离群帧（连续几帧的坏读数），
     * 平滑负责把剩下的抖动磨平。
     * 顺序反过来的话，平滑器会把坏帧也吸进来。
     */
    private val tracker = FormantTracker()

    /**
     * 显示值的限速器。
     *
     * 放在平滑之后 —— 平滑让值可信，限速让过渡不可见。
     * 现场实测：限速 3% 能把 F1 的最大逐帧变化从 97% 压到 3%，
     * 范围从 239–654 收到 402–652。
     */
    private val slew = SlewLimiter()

    /**
     * 这一帧是不是「有人在出声」。
     *
     * ## 为什么必须有这个门控
     *
     * 以前是**每一帧都跑 LPC**，完全不管这帧是语音还是环境噪音。
     * 结果：**静音段也能算出看起来很像元音的共振峰**。
     *
     * 实测（用户录音的静音段，纯环境噪音）：
     * ```
     * 噪音 → 297/1611   455/1318   399/1300   385/1515
     * 噪音 → 936/2136   400/1384   474/1342   394/1413
     * ```
     * 也就是说用户没说话时，界面照样显示「F1=400 F2=1400」——
     * 这是「F1/F2 乱跳」最主要的原因之一。
     *
     * ## 为什么用 YIN 的判定
     *
     * 因为 YIN 已经把语音和噪音分得非常干净。实测五段真人录音：
     *
     * | | clarity 中位 | p10 | p90 |
     * |---|---|---|---|
     * | 语音段 | 0.73–0.85 | ≥ 0.58 | 0.82–0.94 |
     * | 环境噪音 | **0.00** | 0.00 | **0.00** |
     *
     * 噪音里 YIN 直接报 hz = 0（找不到周期）。所以门控几乎白拿 ——
     * YIN 本来就在同一份数据上跑，不额外花算力。
     *
     * 阈值 0.5：语音段最低的 p10 是 0.58，噪音段是 0，中间一大片余量。
     *
     * 实测五段真人录音，clarity 的分布是**双峰**的 ——
     * 要么是 0（17–27% 的帧），要么 ≥0.8（71–81%），中间几乎没有。
     * 所以这一个门控就够了，**不需要**再加能量门控：
     *
     * | | 无门控 F1 σ | 有门控 F1 σ | 无门控 F2 σ | 有门控 F2 σ |
     * |---|---|---|---|---|
     * | 啊 | 102 | **48** | 113 | **53** |
     * | 鹅 | 87 | **24** | 161 | **70** |
     * | 衣 | 69 | **30** | 329 | **224** |
     *
     * （曾试过加一层「帧 RMS 低于历史峰值的 12% 就丢掉」的��量门控。
     * 它挡掉的就是 YIN 已经挡掉的那些帧，属于冗余；
     * 而且它用**历史峰值**做参考，用户忽然变小声时会被误伤。）
     *
     * **默认 true**（放行）：这个类也可能被单独使用（测试、离线分析），
     * 默认放行不会让它们莫名其妙拿不到数据。
     * 引擎在每块数据上都会用 YIN 的判定覆盖它。
     */
    @Volatile
    var voiced: Boolean = true

    /**
     * 连续多少帧被判为语音才真的开始分析。
     *
     * 实测即使加了 clarity 门控，噪音段仍有 2–6% 的单帧毛刺
     * （YIN 偶尔在噪音里找到伪周期且 clarity 还不低）。
     * 要求连续 2 帧（32 ms）就能挡掉这种孤立误判 ——
     * 和 [PitchTracker] 的 onsetFrames 是同一个思路。
     */
    private val onsetFrames: Int = 2

    /** 连续语音帧计数。 */
    private var voicedRun: Int = 0

    /**
     * 测试钩子：在 [process] 压缩缓冲之前调用一次。
     *
     * 只给单元测试用 —— 用来在「推进状态」的**中间**插入另一个线程的操作，
     * 确定性复现跨线程清缓冲的竞态。
     *
     * 公开是因为那个测试用 `Thread.holdsLock` 断言锁的行为，
     * 只能在 JVM 上跑（留在 apps/android 的测试源集里），跨模块看不见 internal。
     */
    @Volatile
    var beforeCompaction: (() -> Unit)? = null

    /** 连续无效帧计数（不是语音 / 算不出共振峰）。 */
    private var invalidRun: Int = 0

    /**
     * 连续多少帧无效才算「真的没人在说话」。
     *
     * ## 为什么不能一帧无效就清空
     *
     * 以前**每个**无效帧都会：
     * ```
     * formants = (0,0,0)      → 界面上的数字变空
     * validFrames = 0         → 「读数不稳」标记闪烁
     * ```
     *
     * 但说话时 clarity 本来就会**短暂跌破阈值**，偶发帧也会算不出 F1/F2。
     * 实测语音段 clarity 的 p10 只有 0.58，意味着约 10% 的帧接近阈值；
     * 每秒出现几次「清空」→ 界面不停地闪。
     *
     * **这是用户反馈「说话的时候数字还在跳」的直接原因。**
     *
     * ## 为什么是 25 帧而不是 8 帧
     *
     * 原来卡 8 帧（≈130 ms）。但**换气就是 100–200 ms** ——
     * 真机实测：说话中间 YIN 连续 8 帧判「非语音」，
     * 于是状态被整个清空，界面显示「还没听到声音」，
     * 而轨迹图上明明还有曲线（轨迹是历史，不会被清）。
     *
     * **同一个画面上「有曲线」和「没听到声音」同时出现** —— 自相矛盾。
     *
     * 现在 25 帧（≈400 ms）：换气不再清空，
     * 真的停止说话才清。
     */
    private val silenceFrames: Int = 25

    /**
     * 共振峰历史（给界面画轨迹用）。
     *
     * 分析器自己持有，UI 直接读 —— 和引擎里的 [PitchHistory] 一样的模式。
     */
    val formantHistory = FormantHistory()

    /**
     * 频谱分析器（11 kHz 域，和 LPC 同一路信号）。
     *
     * 必须**先于** [spectrogramHistory] 初始化 —— 后者要用它的频点数。
     */
    private val spectrogram = Spectrogram(
        sampleRate = lpcRate,
        fftSize = SPECTROGRAM_FFT_SIZE,
        maxHz = SPECTROGRAM_MAX_HZ,
    )

    /**
     * 频谱图历史（给界面画频谱用）。
     *
     * 和 [formantHistory] 是同一路数据的两面：频谱是「整条谱」，
     * 共振峰是「谱上的几个点」。
     */
    val spectrogramHistory = SpectrogramHistory(
        // 环形缓冲要装得下**最长**的那个显示窗口（30 秒）。
        // 界面要显示多少秒由设置里的「回放窗口」决定，
        // 但缓冲一次分配够，省得换设置时重建。
        capacity = AnalysisTiming.capacityFor(AnalysisTiming.MAX_DISPLAY_SECONDS),
        bins = spectrogram.bins,
    )

    /** 频谱列的灰度缓冲。 */
    private val spectrogramGray = ByteArray(spectrogram.bins)

    /** 频谱列的灰度缓冲（int 版本，给 toGray 用）。 */
    private val spectrogramGrayTmp = IntArray(spectrogram.bins)

    /**
     * 诊断用：**分析域（11 kHz）**信号的环形缓冲。
     *
     * ## 为什么要有这个
     *
     * 共振峰分析跑在 11 kHz 域（48 kHz → 16 kHz → 11 kHz）。
     * 要和参照工具对照，就必须让参照工具分析**同一段 11 kHz 样本** ——
     * 否则一边在 48 kHz 上算、一边在 11 kHz 上算，比的是两回事。
     *
     * 存的是**重采样之后、开窗之前**的连续流 ——
     * 正是 LPC 那一帧一帧取窗的那份数据。
     */
    private val analysisRing = FloatArray(ANALYSIS_RING_SECONDS * lpcRate)

    /** 分析域环形缓冲的写指针（下一个写入位置）。 */
    private var analysisWrite = 0

    /** 累计写入的样本数（用来算存了多少）。 */
    private var analysisTotal = 0L

    /**
     * 11 kHz 流的**累计产出样本数**（全局单调递增）。
     *
     * 用来给每一帧标上「在流里的第几个样本」——
     * 对照时按样本位置对齐，比按墙钟时间对齐准得多。
     */
    private var streamTotal = 0L

    /**
     * 把重采样后的样本存进环形缓冲。
     *
     * 只在诊断模式开着时才有意义（正式版不占内存）。
     */
    private fun appendAnalysis(src: FloatArray, count: Int) = lock.withLock<Unit> {
        if (count <= 0) return
        val cap = analysisRing.size
        var off = 0
        var left = count
        while (left > 0) {
            val chunk = minOf(left, cap - analysisWrite)
            copyArray(src, off, analysisRing, analysisWrite, chunk)
            analysisWrite += chunk
            off += chunk
            left -= chunk
            if (analysisWrite == cap) analysisWrite = 0
        }
        analysisTotal += count
    }

    /**
     * 取最近的分析域样本（**按时间顺序**，最新的在最后）。
     *
     * @param out 输出缓冲
     * @return 导出的音频在 11 kHz 流里的**起始样本位置**；
     *         取不到数据时返回 −1。
     *
     * ## 为什么返回值是「起始位置」而不是「样本数」
     *
     * 采集线程一直在往环里写，导出是在**主线程**做的。
     * 如果先拷贝数据、再去读「流总数」，两次读之间流过去的样本就丢了 ——
     * 音频起点会被算偏（实测偏了 469 样本 ≈ 43 ms，
     * 于是所有帧和音频整体错开，看起来像算法有几十赫兹的误差）。
     *
     * 所以：**起始位置必须和拷贝在同一次加锁里算出来。**
     *
     * 加锁的代价：采集线程每写一块要抢一次锁（一次 memcpy），
     * 导出时独占几十毫秒 —— 对实时分析没有影响。
     */
    fun snapshotAnalysis(out: FloatArray): Long = lock.withLock<Long> {
        val cap = analysisRing.size
        // 三重取小：环形容量、已写入总量、**输出缓冲大小**。
        // 少了最后一个，输出缓冲比环形短的时候就越界了。
        val total = minOf(
            minOf(analysisTotal, cap.toLong()),
            out.size.toLong(),
        ).toInt()
        if (total <= 0) return -1L
        val start = (analysisWrite - total + cap) % cap
        val first = minOf(total, cap - start)
        copyArray(analysisRing, start, out, 0, first)
        if (first < total) {
            copyArray(analysisRing, 0, out, first, total - first)
        }
        // 导出的这段是流的最后 total 个样本，
        // 所以它在流里的起点 = 此刻的累计产出 − total。
        return analysisTotal - total
    }

    /** 分析域采样率（= LPC 速率）。 */
    val analysisRate: Int get() = lpcRate

    // ---- 原始逐帧读数（诊断用，做逐帧对照） ----

    /**
     * 原始逐帧共振峰。
     *
     * 存的是 [LpcAnalyzer.extractFormants] 刚算出来的值 ——
     * **没有**经过跟踪器、中位数平滑、限速。
     *
     * 界面上显示的值和这里的值不一样：显示值是平滑过的，
     * 和参照工具的逐帧原始值直接比，比的是平滑，不是算法。
     * 要验证算法，就得比这里的原始值。
     */
    private val rawFrameF1 = FloatArray(RAW_FRAME_CAPACITY)
    private val rawFrameF2 = FloatArray(RAW_FRAME_CAPACITY)
    private val rawFrameF3 = FloatArray(RAW_FRAME_CAPACITY)

    /** 每帧在 11 kHz 流里的**起始样本位置**（全局递增）。 */
    private val rawFramePos = LongArray(RAW_FRAME_CAPACITY)

    /**
     * 每帧分析的**头几个样本值**（诊断用）。
     *
     * 有了它，离线就能在导出的音频里**精确定位**这一帧的窗口 ——
     * 不用猜时间偏移是多少。
     */
    private val rawFrameHead = IntArray(RAW_FRAME_CAPACITY * RAW_FRAME_HEAD_COUNT)

    /** 每帧存几个样本值。 */
    private companion object {
        const val RAW_FRAME_HEAD_COUNT = 4
    }

    /** 原始帧环形缓冲的写指针。 */
    private var rawFrameWrite = 0

    /** 累计产生的原始帧数。 */
    private var rawFrameTotal = 0L

    /**
     * 记一帧原始读数。
     *
     * @param pos 这一帧在 11 kHz 流里的起始样本位置
     */
    private fun recordRawFrame(pos: Long, f: LpcAnalyzer.Formants, head: FloatArray?) {
        rawFrameF1[rawFrameWrite] = f.f1
        rawFrameF2[rawFrameWrite] = f.f2
        rawFrameF3[rawFrameWrite] = f.f3
        rawFramePos[rawFrameWrite] = pos
        if (head != null) {
            for (k in 0 until RAW_FRAME_HEAD_COUNT) {
                rawFrameHead[rawFrameWrite * RAW_FRAME_HEAD_COUNT + k] =
                    (head[k] * 32767f).toInt()
            }
        }
        rawFrameWrite = (rawFrameWrite + 1) % RAW_FRAME_CAPACITY
        rawFrameTotal++
    }

    /**
     * 把原始逐帧读数拷出来（按时间顺序）。
     *
     * @return 帧数
     */
    fun copyRawFrames(
        outPos: LongArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outF3: FloatArray,
        outHead: IntArray,
    ): Int = lock.withLock<Int> {
        val n = minOf(rawFrameTotal, RAW_FRAME_CAPACITY.toLong()).toInt()
        if (n <= 0) return 0
        val start = (rawFrameWrite - n + RAW_FRAME_CAPACITY) % RAW_FRAME_CAPACITY
        for (k in 0 until n) {
            val j = (start + k) % RAW_FRAME_CAPACITY
            outPos[k] = rawFramePos[j]
            outF1[k] = rawFrameF1[j]
            outF2[k] = rawFrameF2[j]
            outF3[k] = rawFrameF3[j]
            for (k2 in 0 until RAW_FRAME_HEAD_COUNT) {
                outHead[k * RAW_FRAME_HEAD_COUNT + k2] =
                    rawFrameHead[j * RAW_FRAME_HEAD_COUNT + k2]
            }
        }
        return n
    }

    /**
     * 11 kHz 流的累计产出样本数（全局位置的上界）。
     *
     * 导出的音频是流的**最后**若干个样本，
     * 所以音频第 0 个样本的全局位置 = 这个数 − 音频的样本数。
     */
    val analysisStreamTotal: Long get() = streamTotal

    /** 分析域环形缓冲里有多少样本。 */
    val analysisAvailable: Int get() = minOf(analysisTotal, analysisRing.size.toLong()).toInt()

    /** 诊断计数（每 16 帧打一次）。 */
    private var diagFrame = 0

    /**
     * 滑动缓冲。
     *
     * 和 [YinPitchDetector] 用同样的窗口/跳帧，所以两边的分析
     * 落在**同一帧数据**上 —— 时间对齐，UI 上能直接叠在一起看。
     */
    private val buf = FloatArray(windowSize + hopSize)
    private var fill = 0

    /** 重采样后的 11 kHz 样本。 */
    private var rateBuf = FloatArray(sampleRate * 2)
    private var rateFill = 0

    /** 重采样的输出暂存区。 */
    private var scratch = FloatArray(1024)

    /** 最近一次的共振峰（原始频率）。 */
    @Volatile
    var formants: LpcAnalyzer.Formants = LpcAnalyzer.Formants(0f, 0f, 0f)
        private set

    /** 有效帧计数（连续有效帧数，用于"信号稳定了"的判断）。 */
    @Volatile
    var validFrames: Int = 0
        private set

    init {
        lpc.prepare(windowSize)
    }

    /**
     * 送入分析域样本（16 kHz）。
     *
     * 内部按 hop 切成一帧一帧地处理，和 YIN 的节奏一致。
     *
     * @param samples 分析支路的样本
     * @param count 有效样本数
     */
    fun process(samples: FloatArray, count: Int, blockEndTimeNs: Long = 0L) = lock.withLock<Unit> {
        if (count <= 0) return

        // ① 16 kHz → 11 kHz。一次处理整块，产出约 11/16 的样本数。
        val maxOut = count * 11 / 16 + 8
        if (scratch.size < maxOut) scratch = FloatArray(maxOut * 2)
        val n = resampler.process(samples, count, scratch)
        if (n > 0) {
            if (rateBuf.size < rateFill + n) {
                rateBuf = rateBuf.copyOf((rateFill + n) * 2)
            }
            copyArray(scratch, 0, rateBuf, rateFill, n)
            rateFill += n
            // 存一份分析域的原始流，诊断对照用
            appendAnalysis(scratch, n)
            streamTotal += n
        }

        // ② 在 11 kHz 上分帧
        var consumed = 0
        while (consumed < rateFill) {
            val chunk = minOf(rateFill - consumed, buf.size - fill)
            copyArray(rateBuf, consumed, buf, fill, chunk)
            fill += chunk
            consumed += chunk
            while (fill >= windowSize) {
                // 这一帧在 11 kHz 流里的起始位置。
                //
                // buf 装的是**最老**的样本，rateBuf 装的是**最新**的，
                // 所以 buf[0] 的全局位置 = 已产出总数 − rateBuf 剩余 − buf 已有。
                val framePos = streamTotal - (rateFill - consumed) - fill
                processWindow(buf, windowSize, framePos)
                copyArray(buf, hopSize, buf, 0, fill - hopSize)
                fill -= hopSize
            }
        }
        if (consumed > 0) {
            // 测试钩子：在压缩缓冲**之前**调用一次。
            //
            // 用来把竞态窗口撑开 —— 见 [FlushStreamingRaceTest]。
            // 正常运行时是 null，一次 volatile 读，可忽略。
            beforeCompaction?.invoke()

            // **只读一次** rateFill。
            //
            // 之前是 `if (rateFill - consumed > 0)` 和
            // `arraycopy(..., rateFill - consumed)` 各读一次 ——
            // 中间如果另一个线程把 rateFill 清零，
            // 条件用的是旧值（通过），长度用的是新值（负数）→
            // `copyArray` 收到负的长度 → 崩溃。
            //
            // 真机崩溃栈：
            // `ArrayIndexOutOfBoundsException: src.length=727 srcPos=177
            //  dst.length=727 dstPos=0 length=-177`
            val remaining = rateFill - consumed
            if (remaining > 0) {
                copyArray(rateBuf, consumed, rateBuf, 0, remaining)
                rateFill = remaining
            } else {
                // 不能让 rateFill 变成负数 ——
                // 下一轮 `copyArray(rateBuf, 0, rateBuf, rateFill, n)`
                // 会用负的下标，又是一次崩溃。
                rateFill = 0
            }
        }

        // 本块的帧写进历史。
        //
        // 时间戳从**块末尾**倒推：一帧的窗覆盖 [start, start+window)，
        // 最后一块的最后一帧结束于块的末尾，所以第 k 帧（从后往前数）
        // 的时刻是 blockEnd − (k+1)×hop。
        if (blockFrameCount > 0) {
            val hopNs = hopSize * 1_000_000_000L / lpcRate
            for (k in 0 until blockFrameCount) {
                val fromEnd = blockFrameCount - k          // 1 = 最后一帧
                val t = if (blockEndTimeNs > 0) blockEndTimeNs - fromEnd * hopNs else 0L
                formantHistory.add(t, blockF1[k], blockF2[k])
                // 频谱列和它的 F1/F2 **同一时刻** ——
                // UI 直接按列对齐，不用再按时间戳换算。
                //
                // 轨迹值用**原始逐帧值**（raw）：平滑值滞后约 190 ms，
                // 换音时轨迹点会落到谱的前面一列上（点不在峰上）。
                // 大数字读数仍然是平滑值（读数要稳）—— 见 blockF1 / blockF1Raw。
                //
                // 频谱列直接从共享缓冲按偏移拷，不再 copyOfRange
                // （以前每帧一个 116 字节的临时数组）。
                spectrogramHistory.add(
                    t,
                    blockGray,
                    k * spectrogram.bins,
                    blockF1Raw[k],
                    blockF2Raw[k],
                    blockF3Raw[k],
                    blockF1[k],
                    blockF2[k],
                )
            }
            blockFrameCount = 0
        }

        // 限速**按数据块**做一次，不是按帧。
        //
        // 一次 process() 里可能连跑好几帧（解码缓冲凑够了一整窗），
        // 如果每帧都放行 3%，一块就能累加出几十个百分点 ——
        // 现场实测出现过 241% 的「单次显示跳变」，就是这么来的。
        // 放在这里，无论内部跑几帧，界面每块最多看到 3% 的变化。
        if (formants.f1 > 0f) {
            val shown = slew.apply(formants.f1, formants.f2)
            if (shown.f1 > 0f) {
                formants = LpcAnalyzer.Formants(shown.f1, shown.f2, formants.f3)
            }
        }

        // 日志必须打在**限速之后** —— 这才是界面真正看到的数。
        // 之前打在 processWindow 里（限速前），一次 process() 跑多帧时
        // 会打出几个中间值，看上去像「138% 的跳变」，其实界面没跳。
        //
        // ## 这里原来漏了 `Diagnostics.enabled` 判断
        //
        // 结果是**每一帧**都打一行（60 行/秒），正式版也一样 ——
        // 而 [Diagnostics] 自己的文档写着「默认关闭：正常使用不该刷日志」。
        // 同一个类里下面那段根列表/频谱的诊断是有开关的，只有这一行没有。
        //
        // 对 iOS 更要命：那边是 `NSLog`，每帧一行会把控制台刷爆。
        if (Diagnostics.enabled && formants.f1 > 0f) {
            Diagnostics.log(
                "SHOW f1=${formatHz(formants.f1)} f2=${formatHz(formants.f2)} " +
                    "f3=${formatHz(formants.f3)} valid=$validFrames",
            )
        }
    }

    /**
     * 本块产生的帧（等整块处理完再写进历史，时间戳才对得准）。
     *
     * [blockF1]/[blockF2] 是**平滑后**的值 —— 给大数字读数用。
     */
    private val blockF1 = FloatArray(64)
    private val blockF2 = FloatArray(64)

    /**
     * 本块每一帧的**原始逐帧** F1/F2/F3（Hz）。
     *
     * 频谱图上的轨迹用的是它们 ——
     * 轨迹必须和频谱列**严格同帧**，否则点会落到谱的前面一列上。
     */
    private val blockF1Raw = FloatArray(64)
    private val blockF2Raw = FloatArray(64)
    private val blockF3Raw = FloatArray(64)

    /** 本块每一帧的频谱列（展平存放，每帧 [spectrogram.bins] 个字节）。 */
    private val blockGray = ByteArray(64 * spectrogram.bins)
    private var blockFrameCount = 0


    /**
     * 一帧拿不到共振峰：短暂中断就**保持原状**，断够久才清空。
     *
     * 见 [silenceFrames] 的说明 —— 这里的关键是
     * **不要在单帧失败时改动任何对外状态**。
     */
    private fun onInvalidFrame() {
        invalidRun++
        if (invalidRun <= silenceFrames) return

        // 真的断了：清一次
        tracker.reset()
        smoother.reset()
        // **限速器不清** —— 它有记忆才挡得住「中断后恢复」那一跳。
        //
        // 现场实测：分析失败 ~130ms 后恢复，限速器如果被清零，
        // 第一帧会**直接接受**新值（因为 f1<=0 走了首帧直取分支），
        // 于是 F2 出现 158% 的单帧跳变 —— 那正是用户看到的「跳」。
        //
        // 保留它的值，恢复时会从上一个显示值**平滑爬过去**。
        formants = LpcAnalyzer.Formants(0f, 0f, 0f)
        validFrames = 0
    }

    /**
     * 处理一帧（16 kHz 域）。
     *
     * @param samples 分析支路的样本
     * @param count 有效样本数
     */
    private fun processWindow(
        samples: FloatArray = buf,
        count: Int = windowSize,
        framePos: Long = -1L,
    ) {
        // ---- 频谱：每一帧都算，不管有没有声音 ----
        //
        // 频谱图必须是**连续**的 —— 静音就是一列黑的，
        // 有声突然开始时能看到那条边界。
        //
        // 之前这段放在门控之后，结果只有发声帧才有列：
        // 8 秒才攒出 13 列，频谱图既不滚动也不连续。
        val slot = blockFrameCount
        if (slot < blockF1.size) {
            val center = count / 2
            val db = spectrogram.analyze(samples, center, count)
            spectrogram.toGray(db, spectrogramGrayTmp)
            for (i in spectrogramGrayTmp.indices) {
                spectrogramGray[i] = spectrogramGrayTmp[i].toByte()
            }
            copyArray(
                spectrogramGray, 0,
                blockGray, slot * spectrogram.bins,
                spectrogram.bins,
            )
            // 这一列的共振峰**先清零**。
            //
            // 不清的话，无效帧会沿用**上一个块**同一槽位留下的旧值 ——
            // 轨迹上会出现一个「其实这一帧没测到」的幽灵点。
            // 有效帧在下面会重新写进来。
            blockF1[slot] = 0f
            blockF2[slot] = 0f
            blockF1Raw[slot] = 0f
            blockF2Raw[slot] = 0f
            blockF3Raw[slot] = 0f
            blockFrameCount++
        }

        // 门控：不是语音就根本不分析。
        // 否则环境噪音会被 LPC 拟合成「看起来很合理」的共振峰，
        // 用户没说话时界面也在跳数。
        if (!voiced) {
            voicedRun = 0
            // 门控掉的帧也要记 —— 对照要看到「这一帧算法没给出读数」，
            // 而不是让这一帧从时间轴上消失。
            if (framePos >= 0L) {
                recordRawFrame(framePos, LpcAnalyzer.Formants(0f, 0f, 0f), samples)
            }
            onInvalidFrame()
            return
        }
        // 起音确认：连续几帧都是语音才开始，挡掉噪音里的孤立误判
        voicedRun++
        if (voicedRun < onsetFrames) {
            if (framePos >= 0L) {
                recordRawFrame(framePos, LpcAnalyzer.Formants(0f, 0f, 0f), samples)
            }
            return
        }

        val ok = lpc.analyze(samples, count)
        val raw = if (ok) lpc.extractFormants() else LpcAnalyzer.Formants(0f, 0f, 0f)

        // ---- 诊断：必须在「判有效」**之前** ----
        //
        // 之前放在有效性判断之后，结果一帧都打不出来 ——
        // F1 被判无效时函数已经 return 了，而那正是最需要看诊断的时候。
        //
        // 每 16 帧（约 256 ms）一行根列表 + 一行原始频谱。
        if (Diagnostics.enabled && ok && ++diagFrame % 16 == 0) {
            val d = lpc.diagnose()
            Diagnostics.log(
                "f=${raw.f1.toInt()}/${raw.f2.toInt()} roots=[${
                    d.roots.joinToString { "${formatHz(it.hz)}(bw${formatHz(it.bandwidthHz)})" }
                }]",
            )
            val spec = lpc.spectrumDb(samples, count)
            if (spec.isNotEmpty()) {
                Diagnostics.log(
                    "SPEC " + spec.joinToString(" ") { "${it.first}:${formatHz(it.second)}" },
                )
            }
        }

        // 原始逐帧读数：**先记下来**，不管后面判不判有效。
        // 对照要看到「算法在这一帧算出了什么」，
        // 哪怕那一帧最后被当成无效帧丢掉了。
        if (framePos >= 0L) {
            recordRawFrame(framePos, raw, samples)
        }

        if (!ok || raw.f1 <= 0f || raw.f2 <= 0f) {
            onInvalidFrame()
            return
        }
        invalidRun = 0
        validFrames++

        // 平滑 —— 显示和频谱轨迹都用平滑后的值。
        //
        // 原始帧的抖动有几十 Hz，直接显示的话数字疯狂跳，
        // 频谱图上的点也会忽上忽下。
        //
        // 用的是**原始频率**，不做声道归一化 ——
        // 归一换算是跨人对比的科研工具，对训练没帮助，
        // 而且它会把「天生的声道差异」也消掉，
        // 但那恰恰是「听起来像不像女性」的一部分。
        val tracked = tracker.add(raw.f1, raw.f2)
        val smooth = smoother.add(tracked.f1, tracked.f2)
        formants = LpcAnalyzer.Formants(smooth.f1, smooth.f2, raw.f3)

        // 记下这一帧的 F1/F2，等整块处理完再带时间戳写进历史。
        //
        // 用的是**上面同一个 slot** —— 频谱列和它的 F1/F2 必须严格对应，
        // 差一帧的话点就会落在谱的前一列上。
        //
        // 两套值：
        // - `blockF1Raw/F2Raw/F3Raw`：**原始逐帧值**，给频谱图上的轨迹用
        //   （轨迹必须和频谱列同帧，否则换音时点落在谱的前面约 190 ms）；
        // - `blockF1/F2`：**平滑后**的值，给大数字读数用（读数要稳）。
        if (slot < blockF1.size) {
            blockF1[slot] = smooth.f1
            blockF2[slot] = smooth.f2
            blockF1Raw[slot] = raw.f1
            blockF2Raw[slot] = raw.f2
            blockF3Raw[slot] = raw.f3
        }

    }

    /**
     * 丢掉缓冲里的半帧（不碰历史、不碰计数器）。
     *
     * 回放结束时用：回放的音频和实时音频是两段不相干的声音，
     * 拼在一帧里算出来的共振峰是个怪值。
     *
     * ## 线程安全
     *
     * 这个方法从**监听线程**调（回放结束），
     * 而 [process] 从**采集线程**调 —— 两个线程。
     *
     * `fill` / `rateFill` 是 `process()` 里的局部推进状态，
     * 它清零的瞬间如果 `process()` 正在推进，就会出现
     * `rateFill - consumed` 变成负数 →
     * `copyArray` 收到负的长度 → **IndexOutOfBoundsException**。
     *
     * 所以 [process] 和这个方法必须用**同一把锁**。
     */
    fun flushStreaming() = lock.withLock<Unit> {
        fill = 0
        rateFill = 0
    }

    /**
     * 清空所有状态 —— **全部推倒重来**。
     *
     * ## 和 [flushStreaming] 的区别
     *
     * | | [flushStreaming] | [reset] |
     * |---|---|---|
     * | 用途 | 回放结束时丢掉半帧 | 分析器整体重新开始 |
     * | 流式缓冲 | 清 `fill` / `rateFill` | 清 `fill` / `rateFill` |
     * | 历史 | **不碰** | **清空** |
     * | 计数器 | **不碰** | 清零 |
     * | 跟踪器 | **不碰** | 清零 |
     *
     * [flushStreaming] 是「**只丢掉半帧**」：
     * 回放的音频和实时音频是两段不相干的声音，
     * 拼在一帧里算出来的共振峰是个怪值；
     * 但那还是同一场分析，历史和计数器得留着。
     *
     * [reset] 是「**全部推倒重来**」：
     * 连历史、连连续帧计数器、连起音确认都一起清。
     * 少清一样，就会把上一段的状态带进新的一段：
     *
     * - `rateFill` 不清 → 重采样缓冲里 `rateFill` 之后残留的旧样本
     *   会被当成新数据，混进第一帧；
     * - `voicedRun` 不清 → 起音确认（要连续 [onsetFrames] 帧）被跳过，
     *   新一段的第一帧就被当成有效帧；
     * - `invalidRun` 不清 → 连续无效帧的计数还是上一段的，
     *   新的一段可能刚开口就被判定成「已经沉默很久」而清空读数。
     */
    fun reset() = lock.withLock<Unit> {
        // ---- 流式缓冲：半帧和重采样后的残留都要丢 ----
        fill = 0
        rateFill = 0
        // ---- 连续帧计数器 ----
        voicedRun = 0
        invalidRun = 0
        // ---- 本块攒的临时帧（时间戳还没写进历史） ----
        blockFrameCount = 0
        // ---- 对外的读数 ----
        validFrames = 0
        formants = LpcAnalyzer.Formants(0f, 0f, 0f)
        // ---- 跟踪 / 平滑 / 限速：都带着上一段的记忆 ----
        tracker.reset()
        smoother.reset()
        slew.reset()
        // ---- 历史：全部推倒重来 ----
        formantHistory.clear()
        spectrogramHistory.clear()
    }
}
