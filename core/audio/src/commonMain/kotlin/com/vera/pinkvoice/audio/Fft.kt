package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 基 2 快速傅里叶变换（迭代版，Cooley–Tukey）。
 *
 * ## 为什么自己写
 *
 * Kotlin/Android 没有内置 FFT。这是 1965 年的算法（Cooley & Tukey），
 * 教科书上的标准形式，任何实现都一样，不涉及第三方许可问题。
 *
 * ## 用法
 *
 * ```kotlin
 * val fft = Fft(256)
 * fft.forward(re, im)     // re/im 长度必须是 size，结果就地写回
 * ```
 *
 * 输入是实数信号时，`im` 全 0 即可；输出是复数谱，
 * 幅度 = √(re² + im²)。
 *
 * ## 频点对应关系
 *
 * 第 k 个频点对应频率 `k × sampleRate / size`。
 * 超过 `size/2` 的频点是**镜像**（实信号的共轭对称），不用看。
 */
class Fft(val size: Int) {

    init {
        require(size > 1 && (size and (size - 1)) == 0) {
            "size 必须是大于 1 的 2 的幂，实际 $size"
        }
    }

    /** 每个频点的旋转因子（只用一半，利用共轭对称）。 */
    private val cosTable = DoubleArray(size / 2)
    private val sinTable = DoubleArray(size / 2)

    /** 位反转置换表。 */
    private val reversed = IntArray(size)

    init {
        for (i in 0 until size / 2) {
            val angle = -2.0 * PI * i / size
            cosTable[i] = cos(angle)
            sinTable[i] = sin(angle)
        }
        var j = 0
        for (i in 0 until size) {
            reversed[i] = j
            var bit = size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
        }
    }

    /**
     * 就地正变换。
     *
     * @param re 实部，长度必须 ≥ [size]
     * @param im 虚部，长度必须 ≥ [size]
     */
    fun forward(re: FloatArray, im: FloatArray) {
        require(re.size >= size && im.size >= size) {
            "输入数组不够长：需要 $size，实际 ${re.size}/${im.size}"
        }

        // ---- 位反转置换 ----
        //
        // 把位序颠倒的下标映射过来，让后续的蝶形运算能就地做。
        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }

        // ---- 蝶形运算 ----
        //
        // 逐级把长度翻倍：len = 2, 4, 8, …, size
        var len = 2
        while (len <= size) {
            val half = len shr 1
            val step = size / len
            var base = 0
            while (base < size) {
                for (k in 0 until half) {
                    val wr = cosTable[k * step]
                    val wi = sinTable[k * step]
                    val a = base + k
                    val b = a + half
                    // 偶数位（蝶形的输入）
                    val tr = (re[b] * wr - im[b] * wi).toFloat()
                    val ti = (re[b] * wi + im[b] * wr).toFloat()
                    // 奇数位（蝶形的输出）
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] = re[a] + tr
                    im[a] = im[a] + ti
                }
                base += len
            }
            len = len shl 1
        }
    }

    /**
     * 正变换后各频点的**幅度**。
     *
     * 结果写进 [out]（长度要够），返回实际写入的个数。
     */
    fun magnitudes(re: FloatArray, im: FloatArray, out: FloatArray): Int {
        val n = minOf(size / 2 + 1, out.size)
        for (k in 0 until n) {
            out[k] = kotlin.math.sqrt(re[k] * re[k] + im[k] * im[k])
        }
        return n
    }
}
