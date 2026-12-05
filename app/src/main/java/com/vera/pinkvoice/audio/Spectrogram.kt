package com.vera.pinkvoice.audio

import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 频谱图分析器：把一段音频变成一列频谱（每个频点的 dB）。
 *
 * ## 和共振峰分析的关系
 *
 * 共振峰分析（[LpcAnalyzer]）给的是**几个点**（F1/F2/F3 的频率），
 * 频谱图给的是**整条谱**。两者叠在一起才能互相印证：
 * 如果谱上 F1 的位置有个明显的峰，而算出来的 F1 正好落在那里，
 * 那这个读数是可信的；如果落在一个谷里，说明读数有问题。
 *
 * ## 参数
 *
 * | 参数 | 值 | 为什么 |
 * |---|---|---|
 * | 分析速率 | **11 kHz** | 和 LPC 同一路信号 —— 这样频谱和共振峰**逐帧对齐**，点不会错位 |
 * | FFT 长度 | **256** | 23.3 ms 的窗（256 点 @ 11 kHz），频点间隔 43 Hz |
 * | 频率范围 | **0 – 5 kHz** | 116 个频点，语音的主要信息都在这以下 |
 *
 * ## 窗函数
 *
 * 用 **Hann 窗**。频谱图的纵向分辨率很重要（相邻谐波要分开），
 * Hann 的旁瓣抑制比矩形窗好得多。
 *
 * （共振峰分析用的是**高斯窗**，那是照参照工具来的；
 * 两者不用同一个窗，因为目的不同：一个是定位共振峰，
 * 一个是画给人看的。）
 *
 * ## dB 的动态范围
 *
 * 每列归一化到自己的最大值会**闪**（每一列的响度都不一样）。
 * 所以这里用**全局的缓慢跟随峰值**：跟着最大响度走，
 * 但降得快、升得慢（升得快的话突然的大声会整屏变白）。
 */
class Spectrogram(
    /** 分析速率（Hz）。 */
    private val sampleRate: Int = 11000,
    /** FFT 长度（必须是 2 的幂）。 */
    private val fftSize: Int = 256,
    /** 显示的最高频率（Hz）。 */
    private val maxHz: Float = 5000f,
    /** 动态范围（dB）。低于峰值这么多就画成全黑。 */
    private val dynamicRangeDb: Float = 70f,
    /**
     * 显示用的频谱倾斜（dB/octave）。
     *
     * ## 为什么需要
     *
     * 语音的声门源谱本身是**每倍频程 -12 dB** 的斜线。
     * 不补偿的话，100 Hz 附近的能量比 3 kHz 高出 50 dB 以上 ——
     * 用同一个 dB 范围画，整张图只有最底下那条是亮的，
     * 共振峰所在的地方全是黑的。
     *
     * 加 +3 dB/oct 的补偿（斜线的四分之一），让高频频段的共振峰能显出来，
     * 又不至于把噪声底也一起提上来。
     *
     * 实测（用真机录音离线对比 0 / 3 / 6 dB/oct 三档）：
     * 0 档低频过亮、高频几乎看不见；6 档整个画面被噪声洗白；
     * 3 档最接近专业频谱图的样子 —— 暗底 + 清楚的共振峰带。
     *
     * 这只是**显示**上的补偿，不影响共振峰的计算 ——
     * LPC 分析用的还是原始信号。
     */
    private val tiltDbPerOctave: Float = 3f,
    /** 倾斜的参考频率（Hz）：这个频率上不做补偿。 */
    private val tiltRefHz: Float = 500f,
    /**
     * 显示用的 gamma 曲线（>1 会压暗低电平）。
     *
     * ## 为什么需要
     *
     * 线性 dB 映射下，噪声底会落在 60–70% 灰度上 ——
     * 整个画面一片灰白，共振峰带反而看不出来。
     *
     * 实测（和参照工具的截图比直方图）：
     * 参照工具是 10%=33% / 50%=46% / 90%=67%，
     * 线性映射出来是 10%=59% / 50%=74% / 90%=87% —— 整体偏亮一档。
     *
     * gamma 2.4 把底部压下去、顶部保留，
     * 直方图形状就接近参照工具了。
     */
    private val gamma: Float = 2.4f,
) {
    private val fft = Fft(fftSize)
    private val re = FloatArray(fftSize)
    private val im = FloatArray(fftSize)

    /** Hann 窗系数。 */
    private val window = FloatArray(fftSize) {
        (0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * it / (fftSize - 1))).toFloat()
    }

    /** 频点间隔（Hz）。 */
    private val binHz = sampleRate.toFloat() / fftSize

    /** 覆盖 0–maxHz 需要的频点数。 */
    val bins: Int = minOf(fftSize / 2 + 1, (maxHz / binHz).toInt() + 1)

    /**
     * 全局峰值（dB 基准）。
     *
     * 上升慢、下降快：突然的大声不会把整屏刷白，
     * 安静下来又能较快恢复对比度。
     *
     * 初值必须**远低于**真实峰值 —— 麦克风电平下的频谱峰值在 -90 dB 附近，
     * 如果从 0 dB 起步，前十几帧会全黑（floor = 0 − 50 = −50 dB，
     * 比所有频点都高）。
     */
    private var peak = -140f

    /** 输出缓冲：一列的 dB 值（长度 [bins]）。 */
    private val column = FloatArray(bins)


    /**
     * 算一列频谱。
     *
     * @param samples 源数据
     * @param offset 这一列的**中心**在源数据里的下标
     * @param count 源数据长度
     * @return 长度 [bins] 的 dB 数组（复用同一个缓冲，下次调用会被覆盖）
     */
    fun analyze(samples: FloatArray, offset: Int, count: Int): FloatArray {
        // 窗的中心对齐到 offset；窗放不下就返回全黑
        val half = fftSize / 2
        val start = offset - half
        if (start < 0 || start + fftSize > count) {
            java.util.Arrays.fill(column, -120f)
            return column
        }

        var sumSq = 0.0
        for (i in 0 until fftSize) {
            val v = samples[start + i] * window[i]
            re[i] = v
            im[i] = 0f
            sumSq += v * v
        }
        if (sumSq <= 1e-12) {
            java.util.Arrays.fill(column, -120f)
            return column
        }

        fft.forward(re, im)

        // 幅度 → dB（带显示倾斜补偿）
        var colMax = -1e9f
        for (k in 0 until bins) {
            // 直流分量（0 Hz）去掉 ——
            // 麦克风有直流偏置，留着会在图的**最底边**画出一条亮线。
            if (k == 0) {
                column[0] = -120f
                continue
            }
            val mag = sqrt(re[k] * re[k] + im[k] * im[k])
            // 幅度归一化：除以窗长的平方根，量纲和样本数无关
            val norm = mag * 2f / (fftSize * windowCoeffSum)
            var db = if (norm <= 1e-10f) -120f else (20.0 * log10(norm.toDouble())).toFloat()
            // 显示倾斜：把声门源的自然衰减补回来一半
            if (tiltDbPerOctave != 0f && k > 0) {
                val hz = k * binHz
                db += tiltDbPerOctave * (ln(hz / tiltRefHz.toDouble()) / ln(2.0)).toFloat()
            }
            column[k] = db
            if (db > colMax) colMax = db
        }

        // 全局峰值的缓慢跟随
        if (colMax > peak) {
            peak += (colMax - peak) * 0.10f      // 升得慢
        } else {
            peak += (colMax - peak) * 0.25f      // 降得快
        }
        // 下限压得很低 —— 麦克风电平本来就低（实测 rms 0.002 ≈ -54 dB），
        // 频谱峰值落在 -100 dB 附近是正常的。
        // 早先把这个下限设成 -60 dB，结果整个频谱都低于门限，全黑。
        if (peak < -160f) peak = -160f


        return column
    }

    /** 窗系数之和（归一化用）。 */
    private val windowCoeffSum: Float by lazy {
        var s = 0f
        for (v in window) s += v
        s
    }

    /**
     * 把一列 dB 映射成 0–255 的灰度值。
     *
     * @param db 一列的 dB 值
     * @param out 输出（长度要够）
     * @return 写入的个数
     */
    fun toGray(db: FloatArray, out: IntArray): Int {
        val floor = peak - dynamicRangeDb
        for (k in 0 until bins) {
            val v = db[k]
            var t = if (v <= floor) 0f else (v - floor) / dynamicRangeDb
            if (t > 0f && gamma != 1f) {
                t = t.pow(gamma)
            }
            val g = (t * 255f).toInt().coerceIn(0, 255)
            out[k] = g
        }
        return bins
    }

    /** 当前全局峰值（诊断用）。 */
    val currentPeak: Float get() = peak
}
