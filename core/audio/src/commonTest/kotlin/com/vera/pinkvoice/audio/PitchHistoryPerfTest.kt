package com.vera.pinkvoice.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 音高历史里「定位最新一条」的等价性验证。
 *
 * ## 背景
 *
 * `copyRange()` 和 `statsIn()` 都要先找到**最新一条**记录，
 * 然后从那里反向扫描。原来的实现是每次调用都空转
 * `repeat(size - 1)` 圈把索引转出来 —— 最多 4096 次。
 *
 * 这两个方法在曲线上**每秒被调 20–30 次**
 * （每帧调 `copyRange`，读数循环调 `statsIn`），
 * 等于每秒十几万次纯无谓的迭代。
 *
 * 现在改成 O(1)：`(head - 1 + capacity) % capacity`。
 * 这个用例把**新算法**的结果和**朴素实现**逐条对比，
 * 确保定位到的还是同一条记录 ——
 * 定位错一条，曲线就会少一个点，或者多扫一圈。
 */
class PitchHistoryPerfTest {

    /** 一条记录的输入（`hz` 是跟踪器处理之后的值）。 */
    private class Rec(
        val timeNs: Long,
        val hz: Float,
        val clarity: Float,
        val rms: Float,
    )

    /**
     * 朴素参考实现：按时间升序取出区间内的记录。
     *
     * 用 [PitchHistory.dump] 拿到环里的真实内容（时间 + 跟踪后的音高），
     * 再按时间把自己记的清晰度 / RMS 对回去 ——
     * 跟踪器会改音高，但不会改清晰度和 RMS。
     */
    private fun reference(
        history: PitchHistory,
        inputs: List<Rec>,
    ): List<Rec> {
        val byTime = inputs.associateBy { it.timeNs }
        return history.dump().map { (t, hz) ->
            val src = byTime.getValue(t)
            Rec(t, hz, src.clarity, src.rms)
        }
    }

    private fun fill(history: PitchHistory, count: Int, startNs: Long = 0L, stepNs: Long = 16_000_000L): List<Rec> {
        val out = ArrayList<Rec>(count)
        for (i in 0 until count) {
            val t = startNs + i * stepNs
            // 频率用 i 编码，方便校验顺序与取值
            val freq = 100f + i
            history.add(t, freq, 0.9f, 0.01f * i)
            out += Rec(t, freq, 0.9f, 0.01f * i)
        }
        return out
    }

    private fun copy(
        history: PitchHistory,
        tMinNs: Long,
        tMaxNs: Long,
    ): List<Rec> {
        val t = LongArray(4096)
        val hz = FloatArray(4096)
        val cl = FloatArray(4096)
        val rms = FloatArray(4096)
        val n = history.copyRange(tMinNs, tMaxNs, t, hz, cl, rms)
        return (0 until n).map { Rec(t[it], hz[it], cl[it], rms[it]) }
    }

    /**
     * 没写满、刚好写满、绕回之后，`copyRange` 都必须和朴素实现一致。
     *
     * 三个状态都要覆盖 —— 定位最新一条的式子在这三种状态下
     * 分别对应 `head == size`、`head` 绕回、`head` 绕回多圈。
     */
    @Test
    fun copyRangeMatchesTheNaiveScanInEveryRingState() {
        val capacity = 64
        val h = PitchHistory(capacity = capacity)
        val inputs = ArrayList<Rec>()

        // 状态 1：没写满（size < capacity）
        inputs += fill(h, 10)
        checkRangeMatches(h, inputs, capacity)

        // 状态 2：刚好写满（size == capacity）
        inputs += fill(h, capacity - 10, startNs = 10L * 16_000_000L)
        checkRangeMatches(h, inputs, capacity)

        // 状态 3：绕回（size == capacity，头已经转了一圈以上）
        inputs += fill(h, capacity * 5, startNs = 64L * 16_000_000L)
        checkRangeMatches(h, inputs, capacity)
    }

    /** `statsIn` 也必须和朴素实现一致。 */
    @Test
    fun statsInMatchesTheNaiveScanInEveryRingState() {
        val capacity = 64
        val h = PitchHistory(capacity = capacity)
        val inputs = ArrayList<Rec>()

        inputs += fill(h, 10)
        checkStatsMatches(h, inputs)

        inputs += fill(h, capacity - 10, startNs = 10L * 16_000_000L)
        checkStatsMatches(h, inputs)

        inputs += fill(h, capacity * 5, startNs = 64L * 16_000_000L)
        checkStatsMatches(h, inputs)
    }

    /**
     * 最新一条必须是**最后写入**的那条。
     *
     * 这是 O(1) 定位的直接后果 ——
     * 定位错了，`copyRange` 就会漏掉最新的一条（或者多绕一圈）。
     */
    @Test
    fun latestRecordIsTheLastOneWritten() {
        val capacity = 64
        for (n in listOf(1, 2, capacity - 1, capacity, capacity + 1, capacity * 3, capacity * 10)) {
            // 每次都要**新开**一个历史 ——
            // 否则上一轮写进去的记录会混进来，条数对不上。
            val h = PitchHistory(capacity = capacity)
            val inputs = fill(h, n, startNs = 0L)
            val all = copy(h, 0L, Long.MAX_VALUE)
            // 环最多装 capacity 条：写超了会把**最老**的挤掉，
            // 但最新一条永远在（这正是这条用例要守的）。
            assertEquals(
                minOf(n, capacity),
                all.size,
                "写入 $n 条后（环容量 $capacity），环里应该留下这些条",
            )
            assertEquals(
                inputs.last().timeNs,
                all.last().timeNs,
                "写入 $n 条后，最新一条的时间应该是最后写入的",
            )
        }
    }

    private fun checkRangeMatches(h: PitchHistory, inputs: List<Rec>, capacity: Int) {
        val ref = reference(h, inputs)
        val windows = listOf(
            0L to Long.MAX_VALUE,
            0L to 100L * 16_000_000L,
            50L * 16_000_000L to 350L * 16_000_000L,
            (capacity * 2 + 10L) * 16_000_000L to (capacity * 3 - 5L) * 16_000_000L,
            200L * 16_000_000L to 200L * 16_000_000L,
        )
        for ((lo, hi) in windows) {
            val expected = ref.filter { it.timeNs in lo..hi }
            val got = copy(h, lo, hi)
            assertEquals(expected.size, got.size, "窗口 [$lo, $hi] 的条数应与朴素实现一致")
            for (i in expected.indices) {
                assertEquals(expected[i].timeNs, got[i].timeNs, "窗口 [$lo, $hi] 第 $i 条的时间")
                assertEquals(
                    expected[i].hz,
                    got[i].hz,
                    1e-6f,
                    "窗口 [$lo, $hi] 第 $i 条的音高",
                )
                assertEquals(expected[i].clarity, got[i].clarity, 1e-6f, "窗口 [$lo, $hi] 第 $i 条的清晰度")
                assertEquals(expected[i].rms, got[i].rms, 1e-6f, "窗口 [$lo, $hi] 第 $i 条的 RMS")
            }
        }
    }

    private fun checkStatsMatches(h: PitchHistory, inputs: List<Rec>) {
        val ref = reference(h, inputs)
        val windows = listOf(
            0L to Long.MAX_VALUE,
            0L to 100L * 16_000_000L,
            50L * 16_000_000L to 350L * 16_000_000L,
            (64 * 2 + 10L) * 16_000_000L to (64 * 3 - 5L) * 16_000_000L,
        )
        for ((lo, hi) in windows) {
            val inRange = ref.filter { it.timeNs in lo..hi }
            val expected = naiveStats(inRange)
            val got = h.statsIn(lo, hi)
            if (expected == null) {
                assertNull(got.avgHz, "窗口 [$lo, $hi] 应该没有统计值")
                continue
            }
            // 平均音高是「可空」的（窗口里没有有声帧时为 null），
            // 所以先比「有/无」，再比数值。
            val expAvg = expected.a
            val gotAvg = got.avgHz
            if (expAvg == null || gotAvg == null) {
                assertEquals(expAvg, gotAvg, "窗口 [$lo, $hi] 的平均音高应同为有或同为无")
            } else {
                assertEquals(expAvg, gotAvg, 1e-4f, "窗口 [$lo, $hi] 的平均音高")
            }
            assertEquals(
                expected.b,
                got.voicedRatio,
                1e-6f,
                "窗口 [$lo, $hi] 的有声比例",
            )
            assertEquals(expected.c, got.avgRms, 1e-6f, "窗口 [$lo, $hi] 的平均 RMS")
            assertEquals(expected.d, got.peakRms, 1e-6f, "窗口 [$lo, $hi] 的峰值 RMS")
        }
    }

    /**
     * 朴素统计：**有声帧**（清晰度 ≥ 0.3、音高 > 0、且电平过 `MIN_VOICED_RMS`）
     * 算音高平均，全部帧算 RMS。
     *
     * 电平这道门是后加的：真机上环境里 -68 dBFS 的 ~100 Hz 嗡嗡声
     * 能通过清晰度门槛，静音时界面上会出现一个音高和一段音域。
     */
    private fun naiveStats(recs: List<Rec>): Tuple4<Float?, Float, Float, Float>? {
        if (recs.isEmpty()) return null
        var voiced = 0
        var hzSum = 0f
        var rmsSum = 0f
        var peak = 0f
        for (r in recs) {
            rmsSum += r.rms
            if (r.rms > peak) peak = r.rms
            if (PitchStats.isAudible(r.hz, r.clarity, r.rms)) {
                voiced++
                hzSum += r.hz
            }
        }
        val avgHz = if (voiced > 0) hzSum / voiced else null
        return Tuple4(avgHz, voiced.toFloat() / recs.size, rmsSum / recs.size, peak)
    }

    /** 四个值的容器（Kotlin 没有内建的元组四元组）。 */
    private data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    /** 窗口里一条都没有时，统计值应该是空的。 */
    @Test
    fun emptyWindowHasNoStats() {
        val h = PitchHistory()
        fill(h, 10)
        val st = h.statsIn(1_000_000_000L, 2_000_000_000L)
        assertNull(st.avgHz, "窗口外不该有平均音高")
        assertEquals(0f, st.voicedRatio, 0f, "窗口外不该有有声比例")
        assertTrue(st.avgRms == 0f, "窗口外不该有 RMS")
    }
}
