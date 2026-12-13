package com.vera.pinkvoice.audio

/**
 * 双二阶陷波器（RBJ cookbook）。
 *
 * 用来挖掉工频嗡声（50/60 Hz 的谐波，常见是 100/120 Hz）。
 * 相对于高通的好处：不会砍掉更低的人声基频。
 */
class BiquadNotch(
    sampleRate: Int,
    centerHz: Double,
    q: Double,
) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        val w0 = 2.0 * kotlin.math.PI * centerHz / sampleRate
        val alpha = kotlin.math.sin(w0) / (2.0 * q)
        val cosw0 = kotlin.math.cos(w0)
        val a0 = 1.0 + alpha
        b0 = 1.0 / a0
        b1 = -2.0 * cosw0 / a0
        b2 = 1.0 / a0
        a1 = -2.0 * cosw0 / a0
        a2 = (1.0 - alpha) / a0
    }

    /** 原地滤波。 */
    fun process(buf: FloatArray, count: Int) {
        val n = minOf(count, buf.size)
        for (i in 0 until n) {
            val x0 = buf[i].toDouble()
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
            buf[i] = y0.toFloat()
        }
    }

    /** 清状态（重新开始采集时）。 */
    fun reset() {
        x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
    }
}
