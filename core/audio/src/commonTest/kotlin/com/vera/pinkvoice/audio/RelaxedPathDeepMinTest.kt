package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 松弛阈值路径：**浅谷不许抢在真基频前面**。
 *
 * ## 这条路径什么时候才走到
 *
 * 严格阈值（cmnd < 0.12）过不去的时候。
 * 钢琴音就是典型：基频很弱、泛音比基频还响，整个信号在真正的基频周期上
 * 并不"完美重复"，严格阈值过不去。
 *
 * ## 坑在哪
 *
 * 旧规则是「取**第一个** cmnd < 0.5 的 τ」。
 * 而信号里除了真正的基频周期，还有**干涉产生的浅谷** ——
 * 196 Hz 的泛音和 98 Hz 的基频打架，在两者之间拉出一个 cmnd ≈ 0.49 的谷。
 *
 * 它只比阈值低一点点，却在扫描顺序上**排在前面** → 被选中 →
 * 报出 215 Hz（钢琴 G2 的八度外）→ 曲线跳上去。
 *
 * 真机实测（Note 20 Ultra + 钢琴）：麦克风里只有 G2 的泛音
 * （196 / 391 / 490 / 587 Hz），**没有 215 Hz**，
 * 但检测器在 215 / 220 / 297 Hz 之间乱跳。
 */
class RelaxedPathDeepMinTest {

    private val rate = 16000

    /**
     * 钢琴味的谐波结构：**基频弱、泛音强**。
     *
     * @param f0 基频
     * @param weakFundamental 基频相对泛音有多弱
     */
    private fun pianoLike(
        f0: Float,
        seconds: Float,
        weakFundamental: Float = 0.15f,
        harmonics: List<Int> = listOf(2, 4, 5, 6, 8),
    ): FloatArray {
        val n = (rate * seconds).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / rate
            var v = weakFundamental * sin(2f * PI.toFloat() * f0 * t)
            for (h in harmonics) {
                // 幅度按 1/h 衰减（真实琴弦的泛音衰减）
                v += (1f / h) * sin(2f * PI.toFloat() * f0 * h * t)
            }
            out[i] = v * 0.2f
        }
        return out
    }

    private fun detect(input: FloatArray): List<Float> {
        val detector = YinPitchDetector(sampleRate = rate)
        val out = ArrayList<Float>()
        detector.process(input, input.size) { hz, _, _ -> if (hz > 0f) out.add(hz) }
        return out
    }

    /**
     * 钢琴味的 G2 必须检出 98 Hz，不能跳到 215 Hz 去。
     *
     * 旧规则下这一条会失败（报 215 Hz）。
     */
    @Test
    fun pianoLikeToneKeepsItsFundamental() {
        val got = detect(pianoLike(98f, 1.0f))
        assertTrue(got.isNotEmpty(), "应当检出基频")
        val med = got.sorted()[got.size / 2]
        val cents = 1200 * kotlin.math.ln(med / 98.0) / kotlin.math.ln(2.0)
        assertTrue(
            abs(cents) < 30.0,
            "钢琴味 G2 应该检出 98 Hz，实际 ${formatHz(med)} Hz（偏 ${cents.toInt()} cent）",
        )
    }

    /** 同样的道理，低音区的几个音都要站得住。 */
    @Test
    fun pianoLikeTonesAcrossTheRange() {
        for (f0 in listOf(65.41f, 73.42f, 82.41f, 98f, 110f, 146.83f)) {
            val got = detect(pianoLike(f0, 1.0f))
            assertTrue(got.isNotEmpty(), "$f0 Hz 应当检出基频")
            val med = got.sorted()[got.size / 2]
            val cents = 1200 * kotlin.math.ln(med / f0) / kotlin.math.ln(2.0)
            assertTrue(
                abs(cents) < 30.0,
                "$f0 Hz 应该检出自己，实际 ${formatHz(med)} Hz（偏 ${cents.toInt()} cent）",
            )
        }
    }

    /**
     * 纯音（没有干涉）不能被这条护栏误伤。
     *
     * 纯音只有一个周期，严格阈值直接过，走不到松弛路径 ——
     * 但护栏的门槛计算（全局最小）也不能把它算坏。
     */
    @Test
    fun pureTonesAreUnaffected() {
        for (f0 in listOf(98f, 147f, 220f, 440f)) {
            val got = detect(pianoLike(f0, 1.0f, weakFundamental = 1f, harmonics = listOf()))
            assertTrue(got.isNotEmpty(), "$f0 Hz 应当检出基频")
            val med = got.sorted()[got.size / 2]
            val cents = 1200 * kotlin.math.ln(med / f0) / kotlin.math.ln(2.0)
            assertTrue(
                abs(cents) < 30.0,
                "纯音 $f0 Hz 应该检出自己，实际 ${formatHz(med)} Hz",
            )
        }
    }
}
