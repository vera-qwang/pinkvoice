package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 挂起结束后，曲线要从**冻结的那一点**接着滚。
 *
 * ## 用户反馈的现象
 *
 * > 播放的时候虽然频率图停下了，但是恢复的时候并没有从停住的位置继续
 *
 * ## 为什么默认会跳
 *
 * 挂起（弹参考音 / AI 说话）期间不往历史里写帧，
 * 曲线的右边界跟着 `latestTimeNs` 走 —— 画面停住 ✓。
 *
 * 但**墙钟还在走**：挂起 0.7 s，恢复后的新帧如果直接拿真实采集时刻打戳，
 * 就比冻结点晚了 0.7 s。右边界一跟着跳，整个画面**往右跳一截**，
 * 中间还留一段空白 —— 看着就是「没从停住的地方继续」。
 *
 * 解法是把挂起这段时间从**显示时间轴**里扣掉：
 * `显示时刻 = 墙钟 − 平移量`，恢复时把平移量设成
 * 「墙钟 − 冻结点的显示时刻」。
 *
 * 两端必须用同一套算法（Android 的 `curveLiveShiftNs`、
 * iOS 的 `curveTimeShift`），所以公式放在共享核心里。
 */
class CurveTimelineTest {

    @Test
    fun `恢复后的第一帧落在冻结点上`() {
        val frozenDisplayNs = 1_700_000_000_000L
        // 弹参考音挂起了 0.7 s，恢复时墙钟已经走到这里。
        val resumeWallClockNs = frozenDisplayNs + 700_000_000L

        val shift = CurveTimeline.resumeShiftNs(resumeWallClockNs, frozenDisplayNs)

        assertEquals(
            "恢复后的第一帧应该正好落在冻结点上，曲线才是从停住的地方接着画",
            frozenDisplayNs,
            CurveTimeline.displayNs(resumeWallClockNs, shift),
        )
    }

    @Test
    fun `恢复之后时间轴继续往前走`() {
        val frozenDisplayNs = 1_700_000_000_000L
        val resumeWallClockNs = frozenDisplayNs + 700_000_000L
        val shift = CurveTimeline.resumeShiftNs(resumeWallClockNs, frozenDisplayNs)

        // 恢复后再过 100 ms，曲线应该往前 100 ms。
        val later = resumeWallClockNs + 100_000_000L
        assertEquals(
            frozenDisplayNs + 100_000_000L,
            CurveTimeline.displayNs(later, shift),
        )
    }

    @Test
    fun `挂起多久就扣多久`() {
        val frozenDisplayNs = 5_000_000_000L
        // 挂起 3 秒。
        val resumeWallClockNs = frozenDisplayNs + 3_000_000_000L
        val shift = CurveTimeline.resumeShiftNs(resumeWallClockNs, frozenDisplayNs)

        assertEquals(
            "挂起 3 秒，时间轴就该整体扣掉 3 秒",
            3_000_000_000L,
            shift,
        )
        assertTrue(
            "平移量不能是负的（否则时间轴会往回走）",
            shift >= 0L,
        )
    }

    @Test
    fun `平移量会把之前扣过的也算进去`() {
        // 之前因为回放扣过 2 秒 —— 再挂起一次，两段要接上。
        val previousShiftNs = 2_000_000_000L
        // 冻结点的**显示**时刻（已经扣过 2 秒了）。
        val frozenDisplayNs = 10_000_000_000L
        // 恢复时墙钟走到「冻结点的墙钟 + 0.5 s」。
        // 冻结点的墙钟 = 显示 + 上次的平移量。
        val resumeWallClockNs = frozenDisplayNs + previousShiftNs + 500_000_000L

        val newShift = CurveTimeline.resumeShiftNs(resumeWallClockNs, frozenDisplayNs)

        assertEquals(
            "新的平移量 = 上次扣的 + 这次挂起的（冻结点是显示坐标，已经扣过一轮）",
            previousShiftNs + 500_000_000L,
            newShift,
        )
    }
}
