package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 人声增强：把「麦克风里那个又小又闷的人声」处理成「耳朵里听着舒服的人声」。
 *
 * ## 解决什么问题
 *
 * 真机上的返听有两个老问题：
 *
 * 1. **小** —— 手机麦克风的增益本来就保守，用户离手机又远。
 *    仓库里那几段真机录音的采集电平只有 **-45 dBFS**，
 *    耳机里听着就"嗯…？听不见"。
 * 2. **闷** —— 手机内置麦克风的高频响应本来就弱，
 *    人声的关键清晰度区间（2–4 kHz）传不上来，听着像从棉花里传出来的。
 *
 * 这个类做三件事，正好对着上面两条：
 *
 * | 环节 | 干什么 | 对应 |
 * |---|---|---|
 * | 清晰度 EQ | 3 kHz 附近峰值提升（最多 +6 dB） | 闷 |
 * | 自动增益 | 按当前电平自动补音量（最多 +18 dB） | 小 |
 * | 软限幅 | 增益把峰值推到满量程时平滑压住 | 补完音量后的破音 |
 *
 * ## 只作用于返听，不碰分析
 *
 * 和 [NoiseGate] 一样的规矩：**分析支路永远看原始信号**。
 * 这个类只挂在播放路径上（Android 的 `VoiceEngine` 采集/回放两处，
 * iOS 的 `MonitorPlayer`），曲线和读数不受影响。
 *
 * ## 强度 0 = 完全透明
 *
 * [strength] 为 0 时 [process] 原样拷贝，一个样本都不改。
 * 这和 [NoiseGate] 的约定一致 —— 用户把滑块拉到 0，
 * 就应该和"这个功能不存在"完全等价。
 *
 * ## 线程
 *
 * **一个实例只给一个线程用。** 里面有滤波器状态（延迟线）和增益状态，
 * 多线程共用会互相污染。参数快照（[params]）是 `@Volatile` 的，
 * UI 线程改强度、音频线程读强度是安全的（和 [NoiseGate] 同一个套路）。
 */
class VoiceEnhancer(private val sampleRate: Int) {

    /**
     * 增强强度，0..1。
     *
     * 0 = 关闭（完全透明），1 = 最强。
     *
     * 它同时控制三件事：清晰度 EQ 的提升量、自动增益的目标电平和上限。
     * 强度低的时候是"轻轻提一点"，强度高的时候是"把嗓子拎出来放大了听"。
     */
    @Volatile
    var strength: Float = 0f
        set(value) {
            val c = value.coerceIn(0f, 1f)
            if (c != field) {
                field = c
                update()
            }
        }

    /**
     * 参数快照（不可变）。
     *
     * 和 [NoiseGate.Params] 同一个理由：[strength] 由 UI 线程写，
     * 系数由音频线程读 —— 必须**整体替换**，
     * 否则一次块处理的中途参数可能变，行为会随线程调度抖动。
     */
    class Params(
        /** 是否启用（强度 > 0）。 */
        val enabled: Boolean,
        /** 清晰度 EQ 的提升量（dB，正数）。 */
        val presenceDb: Float,
        /** EQ 的归一化系数 b0。 */
        val b0: Float,
        /** EQ 的归一化系数 b1。 */
        val b1: Float,
        /** EQ 的归一化系数 b2。 */
        val b2: Float,
        /** EQ 的归一化系数 a1。 */
        val a1: Float,
        /** EQ 的归一化系数 a2。 */
        val a2: Float,
        /** 自动增益的目标 RMS（线性幅度）。 */
        val targetRms: Float,
        /** 自动增益能补的最大倍数（线性）。 */
        val maxGain: Float,
        /** 软限幅的起限点（线性幅度）。 */
        val limitThreshold: Float,
    )

    /** 当前生效的参数快照。整体替换，读的时候只读一次。 */
    @Volatile
    private var params: Params = buildParams(0f)

    // ---- 滤波器状态（延迟线）----

    /** EQ 的输入历史 x[n-1]。 */
    private var x1 = 0f

    /** EQ 的输入历史 x[n-2]。 */
    private var x2 = 0f

    /** EQ 的输出历史 y[n-1]。 */
    private var y1 = 0f

    /** EQ 的输出历史 y[n-2]。 */
    private var y2 = 0f

    // ---- 自动增益状态 ----

    /** 包络的能量（平方）。 */
    private var envSq = 0f

    /** 当前生效的增益（线性倍数）。 */
    private var gain = 1f

    init {
        update()
    }

    /** 强度变化时重算系数。 */
    private fun update() {
        params = buildParams(strength)
    }

    /** 按强度算出整份参数。 */
    private fun buildParams(s: Float): Params {
        if (s <= 0f) {
            // 关闭：EQ 系数全部置零（等价于旁路），增益上限 1（不做任何提升）。
            return Params(
                enabled = false,
                presenceDb = 0f,
                b0 = 0f, b1 = 0f, b2 = 0f, a1 = 0f, a2 = 0f,
                targetRms = 0f,
                maxGain = 1f,
                limitThreshold = LIMIT_THRESHOLD,
            )
        }
        // ---- 清晰度 EQ：3 kHz 峰值提升 ----
        val presenceDb = MAX_PRESENCE_DB * s
        val eq = peakingCoefficients(
            freq = PRESENCE_HZ,
            q = PRESENCE_Q,
            db = presenceDb,
            sampleRate = sampleRate,
        )
        // ---- 自动增益的目标与上限 ----
        // 目标电平随强度往上走：强度低时只是"补一点"，
        // 强度高时才接近"把人声拉到固定的舒适音量"。
        val targetDb = TARGET_DB_MIN + (TARGET_DB_MAX - TARGET_DB_MIN) * s
        val targetRms = dbToLinear(targetDb)
        // 上限同样随强度走 —— 强度低的时候**不该**把很小的声音拉得很大。
        val maxGain = dbToLinear(MAX_BOOST_DB * s)
        return Params(
            enabled = true,
            presenceDb = presenceDb,
            b0 = eq.b0, b1 = eq.b1, b2 = eq.b2, a1 = eq.a1, a2 = eq.a2,
            targetRms = targetRms,
            maxGain = maxGain,
            limitThreshold = LIMIT_THRESHOLD,
        )
    }

    /**
     * 当前参数快照（供单元测试观察）。
     *
     * 和 [NoiseGate.currentParams] 同一个理由：测试要验证
     * 「一整份参数是**一次**发布出去的」，就不能分几次读。
     */
    fun currentParams(): Params = params

    /**
     * 当前生效的自动增益倍数（供单元测试观察）。
     *
     * 单元测试要盯两件事：
     * - 静音之后增益**不能**自己爬上去（那是抽动的根源）；
     * - 增益**永远不小于 1**（返听只补不降）。
     */
    fun currentGain(): Float = gain

    /** 重新开始（停止监听时调用，避免上一段的残留状态影响下一段）。 */
    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
        envSq = 0f
        gain = 1f
    }

    /**
     * 处理一段采样。
     *
     * @param input 输入（-1..1）
     * @param count 样本数
     * @param output 输出（-1..1），可以与 input 是同一个数组
     */
    fun process(input: FloatArray, count: Int, output: FloatArray) {
        // **只取一次快照**，整个块用这一份参数（理由同 [NoiseGate.process]）。
        val p = params
        if (!p.enabled) {
            // 不处理：完全透明。
            copyArray(input, 0, output, 0, count)
            return
        }
        val envCoef = 1f - exp(-1f / (ENV_TAU_S * sampleRate))
        // 增益**变小**要快（怕爆），**变大**要慢（怕抽）。
        val downCoef = 1f - exp(-1f / (AGC_DOWN_S * sampleRate))
        val upCoef = 1f - exp(-1f / (AGC_UP_S * sampleRate))
        val fastUpCoef = 1f - exp(-1f / (AGC_FAST_UP_S * sampleRate))
        for (i in 0 until count) {
            val x = input[i]
            // ---- 1. 清晰度 EQ（双二阶峰值） ----
            // y = b0*x + b1*x1 + b2*x2 - a1*y1 - a2*y2
            val y = p.b0 * x + p.b1 * x1 + p.b2 * x2 - p.a1 * y1 - p.a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            // ---- 2. 电平包络（短时 RMS） ----
            envSq += (y * y - envSq) * envCoef
            val env = sqrt(envSq)
            // ---- 3. 自动增益 ----
            //
            // **只补不降**：desired 至少是 1.0。
            // 返听是"听见自己"，把已经够大的声音压小会让用户觉得设备坏了。
            // 峰值交给软限幅处理。
            //
            // 静音时**冻结**增益：不然增益会在停顿里一路爬到上限，
            // 等下一个字进来就"炸"一下（这就是 AGC 最典型的抽动）。
            val desired = if (env < MIN_ENV) {
                gain
            } else {
                (p.targetRms / env).coerceIn(1f, p.maxGain)
            }
            if (desired != gain) {
                val coef = when {
                    // 变小：快（怕爆音）。
                    desired < gain -> downCoef
                    // 离目标还很远：**快追**。
                    //
                    // 刚开监听时增益从 1 起步，目标可能是 5 倍。
                    // 按平时的慢速度追，第一个字就是小的 ——
                    // 而用户往往正好在这时候开口唱。
                    desired / gain > FAST_ACQUIRE_RATIO -> fastUpCoef
                    // 平常：慢（怕抽动）。
                    else -> upCoef
                }
                gain += (desired - gain) * coef
            }
            // ---- 4. 软限幅 ----
            output[i] = softClip(y * gain, p.limitThreshold)
        }
    }

    /**
     * 软限幅：超过起限点之后平滑地压向满量程。
     *
     * 为什么不是直接 `coerceIn(-1f, 1f)`：
     * 硬削波会在波形上切出平台，听感是"破音"（高频刺耳的方波失真）。
     * 软限幅是连续的，峰值被压扁但没有折角，听感是"鼓起来了"而不是"炸了"。
     *
     * 起限点以下**完全不动** —— 小信号必须线性，否则普通的说话声也会被染色。
     */
    private fun softClip(x: Float, threshold: Float): Float {
        val a = abs(x)
        if (a <= threshold) return x
        val headroom = 1f - threshold
        // tanh 是单调的：从 threshold 连续地爬到 1，永远不会越界。
        val shaped = threshold + headroom * tanh((a - threshold) / headroom)
        return if (x < 0f) -shaped else shaped
    }

    companion object {
        /** 清晰度 EQ 的中心频率（Hz）。 */
        const val PRESENCE_HZ = 3000f

        /** 清晰度 EQ 的 Q 值（约一个八度的带宽）。 */
        const val PRESENCE_Q = 0.9f

        /** 清晰度 EQ 的最大提升量（dB）。强度 1 时取到。 */
        const val MAX_PRESENCE_DB = 6f

        /** 自动增益的目标电平下限（dBFS）：强度接近 0 时。 */
        const val TARGET_DB_MIN = -26f

        /** 自动增益的目标电平上限（dBFS）：强度 1 时。 */
        const val TARGET_DB_MAX = -16f

        /** 自动增益能补的最大量（dB）。强度 1 时取到（约 8 倍）。 */
        const val MAX_BOOST_DB = 18f

        /** 软限幅的起限点（线性幅度）。 */
        const val LIMIT_THRESHOLD = 0.8f

        /** 低于这个电平就认为是静音（增益冻结，不抽动）。 */
        const val MIN_ENV = 0.0015f

        /** 电平包络的时间常数（秒）。 */
        private const val ENV_TAU_S = 0.060f

        /** 增益**变小**的时间常数（秒）—— 快，避免爆音。 */
        private const val AGC_DOWN_S = 0.030f

        /**
         * 增益**变大**的时间常数（秒）—— 慢，避免抽动。
         *
         * 只在「离目标还远」时用（见 [FAST_ACQUIRE_RATIO]）。
         */
        private const val AGC_UP_S = 0.250f

        /** 「离目标还远」的判定：目标增益是当前的几倍。 */
        private const val FAST_ACQUIRE_RATIO = 2f

        /** 快追时的时间常数（秒）。 */
        private const val AGC_FAST_UP_S = 0.080f

        /** dB → 线性幅度。 */
        fun dbToLinear(db: Float): Float =
            10.0.pow((db / 20.0).toDouble()).toFloat()

        /**
         * 双二阶峰值滤波器的系数（RBJ cookbook）。
         *
         * @param freq 中心频率（Hz）
         * @param q Q 值
         * @param db 提升量（dB，正数 = 提升）
         * @param sampleRate 采样率（Hz）
         * @return 归一化后的系数（已经除过 a0）
         */
        internal fun peakingCoefficients(
            freq: Float,
            q: Float,
            db: Float,
            sampleRate: Int,
        ): Biquad {
            val amp = 10.0.pow((db / 40.0).toDouble())
            val w0 = 2.0 * PI.toDouble() * freq / sampleRate
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val b0 = 1.0 + alpha * amp
            val b1 = -2.0 * cosW0
            val b2 = 1.0 - alpha * amp
            val a0 = 1.0 + alpha / amp
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha / amp
            return Biquad(
                b0 = (b0 / a0).toFloat(),
                b1 = (b1 / a0).toFloat(),
                b2 = (b2 / a0).toFloat(),
                a1 = (a1 / a0).toFloat(),
                a2 = (a2 / a0).toFloat(),
            )
        }
    }

    /**
     * 双二阶滤波器的五个系数（已经除过 a0）。
     *
     * y[n] = b0*x[n] + b1*x[n-1] + b2*x[n-2] - a1*y[n-1] - a2*y[n-2]
     */
    class Biquad(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float,
    )
}
