package com.vera.pinkvoice.audio

/**
 * 音高分析流水线 —— **Android 与 iOS 共用同一条链路**。
 *
 * ```
 * 采集（48 kHz）→ FIR 抽取（16 kHz）→ YIN 音高检测 → 音高历史
 * ```
 *
 * ## 为什么必须共用
 *
 * 这个 App 的价值是「看着自己的音高曲线练」。
 * 如果 iOS 上的读数和 Android 不一样（比如差半个档位），
 * 用户在两个平台之间切换就会困惑 ——「同一个声音，读数应该一样」
 * 这个最基本的信任就没了。
 *
 * 而这条链路上**每一环的参数都会影响结果**：
 * FIR 的截止频率与抽头数、YIN 的窗口与跳距、历史的平滑方式。
 * 哪怕只差一个参数，读数就会不一样。
 *
 * 所以不是「照着 Android 的代码在 Swift 里再写一遍」——
 * 那样下一个参数改动就会漂。是**同一份实现**。
 *
 * ## 它包含什么、不包含什么
 *
 * | | 在这里 | 不在这里 |
 * |---|---|---|
 * | 抽取 | ✓ | |
 * | 音高检测 | ✓ | |
 * | 音高历史（跟踪 + 平滑） | ✓ | |
 * | 共振峰 / LPC | | ✓（在 [VoiceQualityAnalyzer] 里，iOS v1 不用） |
 * | 采集 / 播放 | | ✓（各平台自持） |
 * | 返听降噪 | | ✓（降噪**只影响耳朵里听到的**，分析走原始信号） |
 *
 * ## 分析用的是**原始**信号
 *
 * 降噪门会把安静段整段清零，而 YIN 在大段静音里找不到周期 ——
 * 读数会变成「—」。所以分析支路必须走**没降过噪**的那份数据。
 * （Android 那边一直是这样：见 `VoiceEngine` 的采集循环。）
 */
class PitchPipeline(
    /** 采集速率（Hz）。 */
    private val captureRate: Int = 48000,
    /** 分析速率（Hz）—— YIN 在这个速率上跑。 */
    private val analysisRate: Int = 16000,
    /**
     * 音高历史（跟踪 + 平滑 + 窗口统计）。
     *
     * 可以从外面传进来 —— Android 那边界面直接读同一个对象，
     * 不想再多一层间接。
     */
    val history: PitchHistory = PitchHistory(),
) {

    /** 抽头数与生产一致（`VoiceEngine` 用的是默认值 127）。 */
    private val decimator = FirDecimator(
        decimation = (captureRate / analysisRate).coerceAtLeast(1),
        cutOffRatio = 6800.0 / captureRate,
    )

    /**
     * 100 Hz 陷波（工频嗡声的二次谐波）。
     *
     * ## 为什么必须有
     *
     * 两端对「环境嗡声」的处理本来就不一样：
     *
     * - **Android** 用 `VOICE_RECOGNITION` 采集源，多数机型在这个源上
     *   带 **~80–100 Hz 高通 + 噪声抑制**，嗡声进不了分析器；
     * - **iOS** 用 `.measurement` 模式，刻意关掉所有系统处理（为了读数准确），
     *   嗡声原封不动进分析器。
     *
     * 结果：真机上 iOS 每句话开头会闪一个 G2（≈100 Hz）—— 句首噪声门/
     * 掩蔽状态一变，那 100 Hz 就被 YIN 当成音高；Android 没有这个现象。
     *
     * ## 为什么是陷波而不是高通
     *
     * 高通（比如 100 Hz）会把 65–100 Hz 全砍掉，而这个 App 支持到 65 Hz
     * （C2，男低音）。陷波只挖掉 100 Hz 附近 ±6 Hz，其他频段原样通过；
     * 就算真唱 G2（98 Hz），基频被削几 dB，谐波仍在 —— YIN 靠周期性判断，
     * 照样认得出 G2。
     *
     * 放在**抽取之前**（48 kHz 域）：频率低、Q 小，用双二阶足够。
     */
    private val humNotch = BiquadNotch(sampleRate = captureRate, centerHz = 100.0, q = 8.0)

    /** YIN 检测器。 */
    private val detector = YinPitchDetector(sampleRate = analysisRate)

    /** 16 kHz 分析域的数据（复用同一个缓冲，下次调用会覆盖）。 */
    private val analysisBuffer = FloatArray(analysisRate / 8)

    companion object {
        /**
         * 一次能安全提交的**采集样本数**上限。
         *
         * = 分析缓冲容量 × 抽取比。
         *
         * 超过这个数，`decimate` 的产出缓冲就装不下，
         * 多出来的分析样本会被**静默丢掉**（`FirDecimator` 里
         * `if (outCount < out.size)` 直接不写），
         * YIN 的窗口跨过缺口，那一段音高就是错的。
         *
         * 桥的输入缓冲按它来定，契约才闭合。
         */
        fun analysisCapacity(captureRate: Int, analysisRate: Int): Int {
            val decimation = (captureRate / analysisRate).coerceAtLeast(1)
            return (analysisRate / 8) * decimation
        }
    }

    /**
     * 每一块**分析域数据**（16 kHz）的回调。
     *
     * ## 谁需要它
     *
     * AI 实时语音的上行音频要的是 **16 kHz PCM16** ——
     * 而这正好就是抽取之后的那份数据。
     *
     * 所以 AI 那边不用自己再抽一次：
     * **同一份信号**既用来分析，也用来上传。
     * 这样「AI 听到的」和「App 分析的」必然是同一段声音。
     *
     * （Android 那边用 `VoiceEngine` 的 `AnalysisTap` 拿同一份数据。）
     *
     * @param samples 分析域样本（16 kHz，复用同一个缓冲）
     * @param count 有效样本数
     */
    var onAnalysisSamples: ((samples: FloatArray, count: Int) -> Unit)? = null

    /**
     * 每一帧的回调（在写入历史**之前**）。
     *
     * Android 用它给质量分析开门控：
     * 不是语音帧就不跑 LPC，否则环境噪音会被拟合成「看起来很合理」的
     * 共振峰，界面在没人说话时乱跳。
     *
     * 顺序有讲究：**门控要在写历史之前** —— 挂起时两件事都不做。
     */
    var onFrame: ((hz: Float, clarity: Float, rms: Float) -> Unit)? = null

    /**
     * 输入信号相对采集时刻的**固有延迟**（采样数）。
     *
     * 用来给历史打时间戳 —— 时间戳错了，曲线就会相对真实声音偏移。
     *
     * = FIR 的群延迟 + 抽头造成的相位延迟 + YIN 窗口的滞后。
     */
    val analysisDelayInputSamples: Int
        get() = decimator.groupDelayInputSamples +
            (captureRate / analysisRate).coerceAtLeast(1) * detector.analysisLagSamples

    /**
     * 每秒产生多少帧音高。
     *
     * = 分析速率 ÷ YIN 的跳距（16000 / 256 = 62.5）。
     *
     * 画曲线时要按它算「一个窗口需要多少个点」——
     * 点少了曲线只覆盖窗口的一小段，看起来像「只有右半边有数据」。
     */
    val framesPerSecond: Int get() = detector.framesPerSecond

    /**
     * 精确帧率（62.5）。
     *
     * [framesPerSecond] 是 `sampleRate / hopSize` 的 **Int 截断**（62），
     * 用来画曲线算点数时，30 秒窗口会少算 7 个点（约 110 ms）。
     * 这里用帧距反算，是精确值。
     */
    val framesPerSecondExact: Double get() = 1_000_000_000.0 / detector.frameStepNs

    /** 16 kHz 分析域的数据（[decimate] 之后有效）。 */
    val analysis: FloatArray get() = analysisBuffer

    /** 本次最后一帧的检出频率（Hz）。0 = 没检出。 */
    var lastHz: Float = 0f
        private set

    /** 本次最后一帧的清晰度（0..1）。 */
    var lastClarity: Float = 0f
        private set

    /** 本次最后一帧的 RMS。 */
    var lastRms: Float = 0f
        private set

    /**
     * 抽取到分析速率（16 kHz）。
     *
     * 单独拆出来是因为 Android 那边在抽取和检测**之间**还要读一次
     * `AudioTimestamp`（拿采集时刻）—— 那一步不能被检测的运算拖慢，
     * 否则时间戳会偏。
     *
     * @return 抽取之后的样本数（16 kHz 域）
     */
    fun decimate(capture: FloatArray, count: Int): Int {
        val m = decimator.process(capture, count, analysisBuffer)
        if (m > 0) {
            onAnalysisSamples?.invoke(analysisBuffer, m)
        }
        return m
    }

    /**
     * 检测音高并写入历史。
     *
     * @param count [analysis] 里的有效样本数
     * @param timeNs 这一块**最后一个样本**的采集时刻（纳秒）
     * @param suspended true = **冻结曲线**（不写历史）。
     *   AI 说话时用：外放的声音会被麦克风收回去，那段回声画到曲线上
     *   会跟用户自己的声音混在一起。冻结就是不再往历史里写 ——
     *   曲线的「最新时刻」不动，画面就停住了。
     */
    fun detect(count: Int, timeNs: Long, suspended: Boolean = false) {
        if (count <= 0) {
            lastHz = 0f
            lastClarity = 0f
            lastRms = 0f
            return
        }

        // 先收下这一块产出的所有帧，再统一打时间戳。
        //
        // ## 为什么要绕这一下
        //
        // 一块里通常产出 1~2 帧（iOS 一块 21.3 ms，YIN 帧距 16 ms）。
        // 以前**整块共用一个 `timeNs`** —— 于是那 2 帧挤在**同一个横坐标**上，
        // 画出来是一段**竖线**（曲线的「锯齿」就是这么来的）。
        //
        // 现在按「帧在块里的位置」把时间戳摊开：
        // 最后一行对应块末尾（`timeNs`），往前每帧退 `块时长 ÷ 帧数`。
        // 相邻帧因此总是**均匀分开**的，不会重叠。
        var frames = 0
        detector.process(analysisBuffer, count) { hz, clarity, rms ->
            if (suspended) return@process
            lastHz = hz
            lastClarity = clarity
            lastRms = rms
            onFrame?.invoke(hz, clarity, rms)
            if (frames < pendingHz.size) {
                pendingHz[frames] = hz
                pendingClarity[frames] = clarity
                pendingRms[frames] = rms
                frames++
            }
        }
        if (frames == 0) return

        // 帧距是**固定的**（YIN 的 hop = 16 ms），不是「块时长 ÷ 帧数」。
        //
        // 用块时长除帧数的话：一块 21.3 ms 出 2 帧 → 算出 10.7 ms，
        // 两帧被挤近、下一块又拉开，时间轴呈 10.7/21.3 交替的锯齿。
        val stepNs = detector.frameStepNs
        for (k in 0 until frames) {
            val frameNs = timeNs - (frames - 1 - k) * stepNs
            history.add(frameNs, pendingHz[k], pendingClarity[k], pendingRms[k])
        }
    }

    /// 一帧分析结果的暂存（复用的，避免每块分配）。
    ///
    /// ## 为什么是 32
    ///
    /// 一块能产出几帧 = 块长 ÷ 帧距（16 ms @16 kHz）：
    ///
    /// | 块长 | 帧数 |
    /// |---|---|
    /// | 1024 帧 @48k（21 ms，两端都是这个） | 1~2 |
    /// | 4800 帧 @48k（iOS 硬件一次给的量，兜底） | ~6 |
    /// | `inputCapacity` = 12000 @48k（上限） | ~15 |
    ///
    /// 32 够两倍余量。**如果哪天块再变大，这里溢出就等于丢帧** ——
    /// 所以取大一点，别贴着算。
    private val pendingHz = FloatArray(32)
    private val pendingClarity = FloatArray(32)
    private val pendingRms = FloatArray(32)

    /**
     * 处理一块采集数据（抽取 + 检测 + 写历史）。
     *
     * 一步到位的版本 —— iOS 那边不需要在中间插别的操作，用这个。
     *
     * @return 抽取之后（16 kHz 域）的样本数
     */
    fun process(capture: FloatArray, count: Int, timeNs: Long, suspended: Boolean = false): Int {
        // 先挖掉工频嗡声（见 `humNotch`）。
        humNotch.process(capture, count)
        val m = decimate(capture, count)
        detect(m, timeNs, suspended)
        return m
    }

    /**
     * 只重置流式滤波 / 检测器，**保留 history**。
     *
     * 回放结束恢复实时采集时用：重建音频引擎后不能让旧滤波器的半帧
     * 混进新声音，但屏幕上的回放曲线还要继续显示、不能清掉。
     */
    fun resetStreaming() {
        humNotch.reset()
        decimator.reset()
        detector.reset()
        lastHz = 0f
        lastClarity = 0f
        lastRms = 0f
    }

    /** 重新开始（停止监听时调用，避免上一段的残留状态影响下一段）。 */
    fun reset() {
        resetStreaming()
        history.clear()
    }
}
