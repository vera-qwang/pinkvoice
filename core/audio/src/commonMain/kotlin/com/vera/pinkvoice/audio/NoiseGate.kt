package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 返听通路的降噪：**噪声门 + 高通**。
 *
 * 为什么需要：麦克风把整个房间的声音都收进来了。返听是"原样听回自己"，
 * 所以环境底噪、风扇声、远处的说话声会一起进到耳机里——练歌的时候很吵。
 *
 * ## 只作用于返听，不碰分析
 *
 * 分析支路必须保持原样：门限一刀切下去会把**轻声唱**也切掉，
 * 曲线随之断成一段段，音高读数也跟着丢。所以降噪只加在返听这条路上，
 * **曲线和读数永远反映真实的声音**，降噪只影响"耳朵里听到什么"。
 *
 * ## 噪声门
 *
 * 用短时 RMS（10 ms 时间常数）当电平，低于门限就把输出拉到 0。
 * 门限本身随 [level] 从 -70 dB 走到 -25 dB：-70 基本等于不处理，
 * -25 只留很响的部分。
 *
 * 开关门都用斜坡（开 3 ms、关 60 ms），不然门限附近会"哒哒"响。
 *
 * ## 高通
 *
 * 20 Hz 起步、到 80 Hz 为止，砍掉空调、路面那种低频隆隆声。
 * 上限压在 80 Hz 是有意的：男声低音 fundamentals 在 82 Hz 附近，
 * 再往高切就会把基频削掉，练音准时耳朵听到的音色会不对。
 *
 * @param sampleRate 采样率（Hz）
 */
class NoiseGate(private val sampleRate: Int) {

    /**
     * 降噪强度，0..1。
     *
     * 0 = 不处理（完全透明），1 = 最强。
     */
    @Volatile
    var level: Float = 0f
        set(value) {
            val c = value.coerceIn(0f, 1f)
            if (c != field) {
                field = c
                update()
            }
        }

    /**
     * 降噪参数快照（不可变）。
     *
     * ## 为什么不能是三个普通字段
     *
     * [level] 由 **UI 线程**写（引擎的 `noiseReductionLevel` setter），
     * 而门限/高通系数由 **音频线程**在 [process] 里读。
     *
     * `@Volatile` 只保证 [level] **本身**可见：写进普通字段的
     * threshold / hpAlpha / hpEnabled **不保证**另一个线程立刻看到，
     * 更糟的是两个字段可能被读到**不同步的组合**（新 threshold + 旧 alpha）——
     * 表现就是降噪行为随线程调度抖动，同一段声音时开时关。
     *
     * ## 改成不可变快照
     *
     * 三个参数打包成一个不可变对象，用**一个** `@Volatile` 引用整体替换：
     * 一次 volatile 写就同时发布三个字段，不会撕裂；
     * 音频线程在 [process] 开头取一次快照，整个块用这一份，
     * 保证「一个块内系数一致」。
     */
    class Params(
        /** 线性幅度门限。 */
        val threshold: Float,
        /** 高通的一阶系数。 */
        val hpAlpha: Float,
        /** 高通是否启用。 */
        val hpEnabled: Boolean,
        /**
         * 版本号：每次重算 +1。
         *
         * 只给单元测试用 —— 三个字段来自同一个版本，
         * 才说明它们是**一次**发布出去的（没被撕裂）。
         */
        val version: Int,
    )

    /** 当前生效的参数快照。整体替换，读的时候只读一次。 */
    @Volatile
    private var params: Params = Params(0f, 1f, false, 0)

    /** 包络的能量（平方）。 */
    private var envSq = 0f

    /** 平滑后的门增益。 */
    private var gain = 1f

    /** 高通的历史状态。 */
    private var hpPrevIn = 0f
    private var hpPrevOut = 0f

    init {
        update()
    }

    /** 强度变化时重算系数。 */
    private fun update() {
        if (level <= 0f) {
            // 不处理：门限 0、高通关闭。
            // 仍然要**整体替换**快照 —— 三个字段必须一起被发布。
            params = Params(threshold = 0f, hpAlpha = 1f, hpEnabled = false, version = params.version + 1)
            return
        }
        // 门限：-70 dB → -25 dB
        val db = MIN_THRESHOLD_DB + (MAX_THRESHOLD_DB - MIN_THRESHOLD_DB) * level
        val threshold = 10.0.pow((db / 20.0).toDouble()).toFloat()
        // 高通：20 Hz → 80 Hz
        val fc = MIN_HIGHPASS_HZ + (MAX_HIGHPASS_HZ - MIN_HIGHPASS_HZ) * level
        val rc = 1f / (2f * PI.toFloat() * fc)
        val dt = 1f / sampleRate
        val hpAlpha = rc / (rc + dt)
        params = Params(
            threshold = threshold,
            hpAlpha = hpAlpha,
            hpEnabled = true,
            version = params.version + 1,
        )
    }

    /**
     * 当前参数快照（供单元测试观察）。
     *
     * 单元测试要验证「三个参数是一起变的」，
     * 就必须**一次**拿到整份快照 —— 分三次读的话，
     * 中间正好夹着一次更新，读到的仍然是撕裂的组合。
     *
     * 公开是因为测试在**另一个模块**里（共享核心的测试将来会挪到
     * `core/audio` 的 commonTest），`internal` 跨模块看不见。
     */
    fun currentParams(): Params = params

    /** 重新开始（停止监听时调用，避免上一段的残留状态影响下一段）。 */
    fun reset() {
        envSq = 0f
        gain = 1f
        hpPrevIn = 0f
        hpPrevOut = 0f
    }

    /**
     * 处理一段采样。
     *
     * @param input 输入（-1..1）
     * @param count 样本数
     * @param output 输出（-1..1），可以与 input 是同一个数组
     */
    fun process(input: FloatArray, count: Int, output: FloatArray) {
        // **只取一次快照**，整个块用这一份参数。
        //
        // 为什么要这样：UI 线程随时可能在改降噪强度。
        // 如果在循环里逐个读 threshold / hpAlpha / hpEnabled，
        // 一次块处理的中途参数就可能变了 —— 比如门限已经是新的、
        // 高通系数还是旧的，那一段的声音会被用错系数处理。
        // 取一次快照 → 一个块内系数一致，也不会读到撕裂的组合。
        val p = params
        if (!p.hpEnabled) {
            // 不处理：完全透明。
            copyArray(input, 0, output, 0, count)
            return
        }
        val envCoef = 1f - exp(-1f / (ENV_TAU_S * sampleRate))
        val openCoef = 1f - exp(-1f / (OPEN_TAU_S * sampleRate))
        val closeCoef = 1f - exp(-1f / (CLOSE_TAU_S * sampleRate))
        for (i in 0 until count) {
            var x = input[i]
            // 高通一定开着 —— 上面 !p.hpEnabled 已经提前返回了。
            // 一阶高通：y = a*(y_prev + x - x_prev)
            val y = p.hpAlpha * (hpPrevOut + x - hpPrevIn)
            hpPrevIn = x
            hpPrevOut = y
            x = y
            // 短时 RMS 包络
            envSq += (x * x - envSq) * envCoef
            val env = sqrt(envSq)
            val target = if (env >= p.threshold) 1f else 0f
            gain += (target - gain) * (if (target > gain) openCoef else closeCoef)
            output[i] = x * gain
        }
    }

    companion object {
        /** 门限下限（dBFS）：约等于不处理。 */
        const val MIN_THRESHOLD_DB = -70f

        /** 门限上限（dBFS）：很激进。 */
        const val MAX_THRESHOLD_DB = -25f

        /** 高通下限（Hz）：几乎不影响人声。 */
        const val MIN_HIGHPASS_HZ = 20f

        /** 高通上限（Hz）：再高就会削男声基频。 */
        const val MAX_HIGHPASS_HZ = 80f

        /**
         * 默认门限（dBFS）—— **两端共用这一个数**。
         *
         * -50 dBFS 比室内底噪（约 -60 dBFS）高一点：
         * 安静说话不会被切掉，但空调、风扇那种持续底噪会被压掉。
         *
         * ## 为什么要收进核心
         *
         * 之前两端各写各的：Android 是 -50 dBFS（UI 里算成 0.44），
         * iOS 直接默认 **0（完全旁路）** —— 同一个 App 两套默认听感，
         * 而且都跟 README 的「默认关着」对不上。
         * 现在默认值只有一个来源，两端都读它。
         */
        const val DEFAULT_THRESHOLD_DB = -50f

        /** 默认门限对应的 [level]（0..1）。 */
        val DEFAULT_LEVEL: Float
            get() = (DEFAULT_THRESHOLD_DB - MIN_THRESHOLD_DB) /
                (MAX_THRESHOLD_DB - MIN_THRESHOLD_DB)

        /** [level] 对应的门限（dBFS）—— UI 显示用。 */
        fun thresholdDb(level: Float): Float =
            MIN_THRESHOLD_DB + (MAX_THRESHOLD_DB - MIN_THRESHOLD_DB) *
                level.coerceIn(0f, 1f)

        /** 包络时间常数（秒）。 */
        private const val ENV_TAU_S = 0.010f

        /** 开门斜坡时间常数（秒）。 */
        private const val OPEN_TAU_S = 0.003f

        /** 关门斜坡时间常数（秒）。 */
        private const val CLOSE_TAU_S = 0.060f
    }
}
