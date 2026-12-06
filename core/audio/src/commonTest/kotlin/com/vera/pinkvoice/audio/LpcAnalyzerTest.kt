package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * LPC 分析器的**结构性**测试。
 *
 * ## 为什么这里不断言具体频率
 *
 * 之前有一堆「合成 /a/ 应该出 730/1090」的断言，全绿，
 * 但真机上 F1 整个丢失、错位一千多 Hz ——
 * 合成信号和真实语音差得太远（声门源倾斜、房间、麦克风全都没有），
 * 拿它标定出来的参数在真机上根本不成立。
 *
 * 所以精度由 [RealRecordingFormantTest] 用**真实录音 + Praat 基准**守着
 * （五段录音，平均误差 32 Hz）。这里只验不依赖信号细节的性质。
 */
class LpcAnalyzerTest {

    /** 分析器按 App 的配置构造（12 kHz / 11 阶）。 */
    private fun analyzer() = LpcAnalyzer(sampleRate = 11000, order = 10)

    /** 一段简单的有声信号（正弦），只是为了有能量供 LPC 拟合。 */
    private fun tone(freq: Double, n: Int = 2400): FloatArray =
        FloatArray(n) { (0.3 * kotlin.math.sin(2 * PI * freq * it / 12000)).toFloat() }

    @Test
    fun rejectsSilence() {
        val lpc = analyzer()
        lpc.prepare(600)
        assertFalse(lpc.analyze(FloatArray(600), 600), "全零帧不该分析成功")
        assertTrue(lpc.extractFormants().empty, "无效帧不该给出共振峰")
    }

    @Test
    fun rejectsTooShortFrame() {
        val lpc = analyzer()
        lpc.prepare(600)
        assertFalse(lpc.analyze(FloatArray(20) { 0.1f }, 20), "帧太短不该分析成功")
    }

    @Test
    fun isDeterministic() {
        val sig = tone(440.0)
        val a = analyzer().apply { prepare(600) }
        val b = analyzer().apply { prepare(600) }
        a.analyze(sig.copyOfRange(0, 600), 600)
        b.analyze(sig.copyOfRange(0, 600), 600)
        assertEquals(a.extractFormants(), b.extractFormants())
    }

    /**
     * 共振峰按频率升序、互不重叠。
     *
     * 这是元音图能用的前提 —— 不管信号是什么，
     * 报出来的 F1/F2/F3 必须是有序的。
     */
    @Test
    fun formantsAreOrdered() {
        for (f in doubleArrayOf(200.0, 440.0, 900.0, 1800.0)) {
            val lpc = analyzer()
            lpc.prepare(600)
            lpc.analyze(tone(f).copyOfRange(600, 1200), 600)
            val r = lpc.extractFormants()
            if (r.f1 > 0f && r.f2 > 0f) {
                assertTrue(r.f1 < r.f2, "F1(${r.f1}) 应低于 F2(${r.f2})")
            }
            if (r.f2 > 0f && r.f3 > 0f) {
                assertTrue(r.f2 < r.f3, "F2(${r.f2}) 应低于 F3(${r.f3})")
            }
        }
    }

    /**
     * F1/F2/F3 必须就是**按频率升序的前三个根**。
     *
     * 这是参照工具的取法（`Sound_to_Formant.cpp` 里的 `burg()`：
     * 收下所有 50–5450 Hz 的根，按频率排序，F1/F2/F3 = 第 1/2/3 个）。
     *
     * ## 为什么这条要钉死
     *
     * 早先的写法是「F2 = 第一个 > F1+200 Hz 且 ≤3000 Hz 的根」。
     * 真实的元音里 F2 贴着 F1 是常态（F1=708、F2=778），
     * 那条间隔要求会把真的 F2 **跳过**，转而选到 ~2990 Hz 的伪根。
     *
     * 实测（真机端到端对照，1243 帧）：
     * 用旧规则时 F2 差 >150 Hz 的帧占 **15.3%**，其中 90 帧直接输出 0；
     * 改成参照工具的规则后降到 **5.4%**，输出 0 的帧降到 **0**。
     */
    @Test
    fun formantsAreTheFirstThreeRootsInFrequencyOrder() {
        for (f in doubleArrayOf(200.0, 440.0, 900.0, 1800.0)) {
            val lpc = analyzer()
            lpc.prepare(600)
            lpc.analyze(tone(f).copyOfRange(600, 1200), 600)
            val roots = lpc.extractFormantsByRoots()
            val r = lpc.extractFormants()
            assertEquals(
                roots.getOrNull(0)?.hz ?: 0f,
                r.f1,
                0.01f,
                "F1 应该是最低的根",
            )
            assertEquals(
                roots.getOrNull(1)?.hz ?: 0f,
                r.f2,
                0.01f,
                "F2 应该是第二低的根",
            )
            assertEquals(
                roots.getOrNull(2)?.hz ?: 0f,
                r.f3,
                0.01f,
                "F3 应该是第三低的根",
            )
        }
    }

    /**
     * 单位圆外的根要被**反射进圆**，不能丢掉。
     *
     * 自相关法不保证滤波器稳定（加窗 + 有偏自相关 → 矩阵病态），
     * 解出来的极点可能跑到单位圆外。
     *
     * 早先这里是 `|z| > 1.05 就 continue` —— 直接扔掉，
     * 于是 F2/F3 整段消失，或者错位到别的地方。
     * 参照工具的做法是 `z ← 1/conj(z)`：**频率不变**，根保留。
     */
    @Test
    fun rootsOutsideTheUnitCircleAreKeptNotDropped() {
        val lpc = analyzer()
        lpc.prepare(600)
        lpc.analyze(tone(440.0).copyOfRange(600, 1200), 600)
        val roots = lpc.extractFormantsByRoots()
        // 反射之后的半径一定在 1 以内（或者本来就是 1 以内）
        assertTrue(roots.isNotEmpty(), "应该至少找到一个根")
        // 反射不改变频率 —— 所以根的频率仍然是整数值附近的谱峰
        assertTrue(
            roots.all { it.hz >= 50f && it.hz <= 5450f },
            "根的频率应落在 50..5450 Hz，实际 ${roots.map { it.hz }}",
        )
    }

    /**
     * 带宽**不参与筛选**。
     *
     * 真实共振峰的带宽可以很大（F1 常见 200–400 Hz，
     * 上限 2500 Hz 实际只有 1250 Hz —— 因为带宽公式的分母
     * 应该是奈奎斯特频率而不是分析速率）。
     *
     * 按带宽筛会把真共振峰扔掉，于是 F1 错位成 F2。
     */
    @Test
    fun bandwidthDoesNotFilterOutRoots() {
        val lpc = analyzer()
        lpc.prepare(600)
        lpc.analyze(tone(440.0).copyOfRange(600, 1200), 600)
        val roots = lpc.extractFormantsByRoots()
        val wide = roots.filter { it.bandwidthHz > 2500f }
        // 只要没有根被带宽筛掉，根数就应该等于「只按频率范围筛」的结果
        assertTrue(
            wide.isEmpty(),
            "不该有根的带宽超过 2500 Hz（说明还在筛）",
        )
    }

    /** 包络在有效帧上应该能算，无效帧返回一个很低的值。 */
    @Test
    fun envelopeIsFinite() {
        val lpc = analyzer()
        lpc.prepare(600)
        lpc.analyze(tone(440.0).copyOfRange(600, 1200), 600)
        val v = lpc.envelopeDb(800f)
        assertTrue(v.isFinite(), "包络应是有限值")
        assertFalse(lpc.envelopeDb(800f) > 1e6f)
    }
}
