package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回放时间轴的换算。
 *
 * ## 这里要钉住的是什么
 *
 * 蓝牙耳机下频谱图/F0 曲线比耳朵听到的内容早约 390 ms（A2DP 实测
 * 378–410 ms）。根因是消费进度跟着**墙钟**走，而墙钟走的是
 * 「写进 AudioTrack 的进度」，不是「播出去的进度」。
 *
 * 所以最关键的一条断言是：
 *
 * > **把墙钟往前拨 390 ms，消费进度不许跟着多走 390 ms。**
 *
 * 只要这一条钉住了，「图形超前」这个 bug 就不可能再回来。
 */
class ReplayTimelineTest {

    /** 48 kHz，和真机的采集速率一致。 */
    private val rate = 48_000

    /**
     * 锚定：回放帧 0 在通道里的位置是 1000（第 1000 帧之前是实时返听的内容）。
     */
    private fun anchored(): ReplayTimeline {
        val t = ReplayTimeline(rate)
        t.begin(originPosition = 1000L, nowNs = 1_000_000_000L)
        return t
    }

    @Test
    fun consumptionFollowsThePresentedPositionNotTheWallClock() {
        val t = anchored()

        // 回放开始：呈现位置 = 锚点 → 一帧都还没听到。
        t.onSample(presentedPosition = 1000L, nanoTime = 1_000_000_000L)
        assertEquals("刚开始还没听到任何一帧", 0L, t.framesHeard())

        // 过了 100 ms，呈现位置往前挪了 100 ms 的帧数（4800 帧）。
        val elapsedNs = 100_000_000L
        val frames = rate * elapsedNs / 1_000_000_000L
        t.onSample(presentedPosition = 1000L + frames, nanoTime = 1_000_000_000L + elapsedNs)
        assertEquals("应该听到 100 ms 的内容", frames, t.framesHeard())
    }

    @Test
    fun advancingTheWallClockDoesNotAdvanceTheConsumption() {
        val t = anchored()
        t.onSample(presentedPosition = 1000L, nanoTime = 1_000_000_000L)

        // 模拟蓝牙：墙钟走了 390 ms，但**呈现位置一动没动**
        // （声音还堵在蓝牙链路里没送到耳朵）。
        val btDelayNs = 390_000_000L
        t.onSample(presentedPosition = 1000L, nanoTime = 1_000_000_000L + btDelayNs)

        assertEquals(
            "墙钟走了 390 ms，但呈现位置没动 → 消费进度不许动",
            0L,
            t.framesHeard(),
        )

        // 旧的做法（纯墙钟）会多走 390 ms 的帧数 —— 这正是要修的偏差。
        val oldWay = t.framesHeardByClock(1_000_000_000L + btDelayNs)
        assertEquals(
            "旧算法会多消费 390 ms 的帧",
            rate * btDelayNs / 1_000_000_000L,
            oldWay,
        )
        assertTrue("两者必须差得开", oldWay - t.framesHeard() >= rate * 0.38)
    }

    @Test
    fun theTimestampsAdvanceLinearlyWithTheFramePosition() {
        val t = anchored()
        val startNs = 1_000_000_000L
        t.onSample(presentedPosition = 1000L, nanoTime = startNs)

        // 每帧 1/48000 秒。
        val frameNs = 1_000_000_000L / rate
        for (k in 0 until 5) {
            assertEquals(
                "第 $k 帧的可听时刻",
                startNs + k * frameNs,
                t.audibleTimeNs(k.toLong()),
            )
        }
    }

    @Test
    fun theAudibleTimeLagsTheWallClockByTheBufferingDelay() {
        val t = anchored()
        val startNs = 1_000_000_000L
        val delayNs = 390_000_000L

        // 呈现位置停在锚点（声音全堵在链路里），
        // 但墙钟已经走了 390 ms。
        t.onSample(presentedPosition = 1000L, nanoTime = startNs + delayNs)

        // 还没听到任何一帧 → 消费进度是 0；
        // 而第 0 帧「被听到」的时刻，按推算是**将来**（390 ms 之后）。
        assertEquals(0L, t.framesHeard())
        assertEquals(
            "第 0 帧要到 390 ms 之后才被听到",
            startNs + delayNs,
            t.audibleTimeNs(0L),
        )
    }

    @Test
    fun consumptionIsZeroBeforeTheFirstTimestamp() {
        val t = anchored()
        // 还没有任何采样：拿不到位置 → 一帧都不消费（而不是按墙钟乱跑）。
        assertEquals("没有采样就不能消费", 0L, t.framesHeard())
        assertTrue("锚定是成立的（只是还没有位置信息）", t.isAnchored)
    }

    @Test
    fun theTimelineIsNotAnchoredUntilBeginIsCalled() {
        val t = ReplayTimeline(rate)
        t.onSample(presentedPosition = 500L, nanoTime = 1L)
        assertEquals("没锚定就不能消费", 0L, t.framesHeard())
        assertTrue("没锚定", !t.isAnchored)
    }

    @Test
    fun aNegativeOffsetIsClampedToZero() {
        val t = anchored()
        t.onSample(presentedPosition = 1000L, nanoTime = 1_000_000_000L)

        // 通道被 stop()/flush() → 呈现位置**倒退**。
        // 这不是回绕（回绕要能对上墙钟时间），所以夹到 0。
        t.onSample(presentedPosition = 900L, nanoTime = 1_000_000_000L + 1_000_000L)
        assertEquals("倒退不能当成进度", 0L, t.framesHeard())
    }

    @Test
    fun aThirtyTwoBitWrapIsUnwrapped() {
        val t = anchored()
        val startNs = 1_000_000_000L

        // 锚点在 32 位计数器的顶端附近。
        t.begin(originPosition = 0xFFFF_FFF0L, nowNs = startNs)
        // 过了 32 帧 → 计数器回绕到 0x10。
        val wrapped = 0x10L
        t.onSample(presentedPosition = wrapped, nanoTime = startNs + 32 * 1_000_000_000L / rate)
        assertEquals("回绕要被解开", 32L, t.framesHeard())
    }

    @Test
    fun aWrapThatDoesNotMatchTheWallClockIsTreatedAsAReset() {
        val t = anchored()
        val startNs = 1_000_000_000L

        // 锚点很大、当前值很小，看起来像回绕，
        // 但只过了 1 ms —— 回绕解释要 24.9 小时，说不通 → 当成重置。
        t.begin(originPosition = 0xF000_0000L, nowNs = startNs)
        t.onSample(presentedPosition = 0x10L, nanoTime = startNs + 1_000_000L)
        assertEquals("说不通的回绕按重置处理", 0L, t.framesHeard())
    }

    @Test
    fun resetClearsTheAnchor() {
        val t = anchored()
        t.onSample(presentedPosition = 5000L, nanoTime = 2_000_000_000L)
        assertTrue(t.framesHeard() > 0L)
        t.reset()
        assertEquals("重置之后没有进度", 0L, t.framesHeard())
        assertTrue("重置之后不算锚定", !t.isAnchored)
    }

    @Test
    fun theClockFallbackMatchesTheOldBehaviour() {
        val t = anchored()
        val now = 1_000_000_000L + 500_000_000L
        assertEquals(
            "降级路径 = 旧的墙钟算法",
            rate * 500_000_000L / 1_000_000_000L,
            t.framesHeardByClock(now),
        )
    }

    @Test
    fun theAudibleTimeIsMonotonicInTheFrameOffset() {
        val t = anchored()
        val startNs = 1_000_000_000L
        val frames = rate.toLong()
        t.onSample(presentedPosition = 1000L + frames, nanoTime = startNs + 1_000_000_000L)

        var last = Long.MIN_VALUE
        for (k in 0 until 2000L) {
            val t2 = t.audibleTimeNs(k)
            assertTrue("第 $k 帧的时间戳必须递增", t2 > last)
            last = t2
        }
    }
}
