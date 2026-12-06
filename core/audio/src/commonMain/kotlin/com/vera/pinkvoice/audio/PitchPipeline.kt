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

    /** YIN 检测器。 */
    private val detector = YinPitchDetector(sampleRate = analysisRate)

    /** 16 kHz 分析域的数据（复用同一个缓冲，下次调用会覆盖）。 */
    private val analysisBuffer = FloatArray(analysisRate / 8)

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
        detector.process(analysisBuffer, count) { hz, clarity, rms ->
            if (suspended) return@process
            lastHz = hz
            lastClarity = clarity
            lastRms = rms
            onFrame?.invoke(hz, clarity, rms)
            history.add(timeNs, hz, clarity, rms)
        }
    }

    /**
     * 处理一块采集数据（抽取 + 检测 + 写历史）。
     *
     * 一步到位的版本 —— iOS 那边不需要在中间插别的操作，用这个。
     *
     * @return 抽取之后（16 kHz 域）的样本数
     */
    fun process(capture: FloatArray, count: Int, timeNs: Long, suspended: Boolean = false): Int {
        val m = decimate(capture, count)
        detect(m, timeNs, suspended)
        return m
    }

    /** 重新开始（停止监听时调用，避免上一段的残留状态影响下一段）。 */
    fun reset() {
        decimator.reset()
        detector.reset()
        history.clear()
        lastHz = 0f
        lastClarity = 0f
        lastRms = 0f
    }
}
