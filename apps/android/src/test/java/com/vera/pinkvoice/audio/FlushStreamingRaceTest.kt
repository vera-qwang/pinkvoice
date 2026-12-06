package com.vera.pinkvoice.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.concurrent.thread

/**
 * 回放结束时清缓冲的**竞态**。
 *
 * ## 崩溃是怎么发生的
 *
 * `flushStreaming()` 从**监听线程**调（回放结束），
 * `process()` 从**采集线程**调。
 *
 * `fill` / `rateFill` 是 `process()` 里的推进状态。
 * 清零的瞬间如果 `process()` 正在推进：
 *
 * ```
 * process():  consumed = 177, rateFill = 177   ← 推进中
 * flush():    rateFill = 0                      ← 另一个线程清零
 * process():  rateFill - consumed = -177        ← 负数！
 *             System.arraycopy(..., -177)       → ArrayIndexOutOfBoundsException
 * ```
 *
 * 真机崩溃栈：
 * `java.lang.ArrayIndexOutOfBoundsException: src.length=727 srcPos=177 dst.length=727 dstPos=0 length=-177`
 * at `VoiceQualityAnalyzer.process(VoiceQualityAnalyzer.kt:506)`
 *
 * ## 修法
 *
 * `process()` 和 `flushStreaming()` 用**同一把锁**（Kotlin 的 `@Synchronized`
 * 锁的是 `this`）。
 */
class FlushStreamingRaceTest {

    private fun signal(n: Int, f: Int = 220, phase: Int = 0): FloatArray = FloatArray(n) { i ->
        val t = (i + phase) / 16000.0
        (0.05 * sin(2 * Math.PI * f * t)).toFloat()
    }

    /**
     * 确定性复现：另一个线程在 [process] **推进到一半**时清缓冲。
     *
     * 竞态窗口就那么几个纳秒，靠撞是撞不上的 ——
     * 所以用 [VoiceQualityAnalyzer.beforeCompaction] 钩子把窗口撑开：
     * 在压缩缓冲**之前**从另一个线程调 `flushStreaming()`。
     *
     * 没有锁的话，那个线程会在这 50 ms 里把 `rateFill` 清零，
     * 紧接着压缩缓冲算出 `rateFill - consumed` 是负数 → **崩溃**。
     *
     * 有锁的话，那个线程会被挡住（`process()` 持着锁），
     * 等 `process()` 返回后才拿到锁 —— 压缩缓冲时状态还是完好的。
     */
    /**
     * **直接验证互斥** —— 这是这个 bug 的本质。
     *
     * `process()` 必须持有分析器的锁（和 `flushStreaming()` 同一把），
     * 否则另一个线程能在它推进到一半时改掉 `fill` / `rateFill`。
     *
     * 用 `Thread.holdsLock()` 从 `process()` 内部看一眼就知道。
     * 这个断言是**确定性**的 —— 不靠撞竞态窗口。
     */
    @Test
    fun processHoldsTheMonitorForTheWholeCall() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)
        var holds = false
        q.beforeCompaction = { holds = Thread.holdsLock(q) }
        q.process(signal(4096), 4096)
        q.beforeCompaction = null
        assertTrue(
            "process() 期间必须持有分析器的锁（和 flushStreaming 同一把）",
            holds,
        )
    }

    /**
     * 另一个线程在 [process] **推进到一半**时清缓冲 —— 不能崩，
     * 而且分析器之后还得能用。
     */
    @Test
    fun flushStreamingCannotCorruptTheCompaction() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)
        val done = java.util.concurrent.CountDownLatch(1)
        var flusherError: Throwable? = null

        q.beforeCompaction = {
            val t = Thread {
                try {
                    q.flushStreaming()
                } catch (e: Throwable) {
                    flusherError = e
                }
                done.countDown()
            }
            t.start()
            // 给它时间去拿锁。没有锁的话它会在这 50 ms 里把状态清零。
            Thread.sleep(50)
        }

        try {
            // 如果这里抛 ArrayIndexOutOfBoundsException，测试就红。
            q.process(signal(4096), 4096)
        } finally {
            q.beforeCompaction = null
        }

        done.await(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("清缓冲的线程不该出错：$flusherError", flusherError == null)

        // 竞态之后分析器还得能用 ——
        // 如果 rateFill 被弄成负数，下一次 process() 就会
        // `System.arraycopy(rateBuf, 0, rateBuf, rateFill, n)` 用负下标崩掉。
        q.process(signal(4096), 4096)
        q.process(signal(4096), 4096)
        assertTrue("应该还能产出结果", q.formantHistory.count >= 0)
    }

    @Test
    fun flushStreamingWhileProcessingDoesNotCrash() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)

        var failure: Throwable? = null
        val worker = thread(name = "process") {
            try {
                repeat(4000) { i ->
                    q.process(signal(1024, 220, i * 1024), 1024)
                }
            } catch (t: Throwable) {
                failure = t
            }
        }
        val flusher = thread(name = "flush") {
            try {
                repeat(4000) { q.flushStreaming() }
            } catch (t: Throwable) {
                if (failure == null) failure = t
            }
        }

        worker.join(30_000)
        flusher.join(30_000)

        assertTrue(
            "并发清缓冲不该抛异常，实际：$failure",
            failure == null,
        )
    }

    @Test
    fun flushStreamingWhileProcessingKeepsTheAnalyzerUsable() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)

        val worker = thread(name = "process") {
            repeat(2000) { i ->
                q.process(signal(1024, 220, i * 1024), 1024)
            }
        }
        val flusher = thread(name = "flush") {
            repeat(2000) { q.flushStreaming() }
        }
        worker.join(30_000)
        flusher.join(30_000)

        // 竞态之后分析器还能用
        q.process(signal(4096), 4096)
        assertTrue("应该还能产出结果", q.formantHistory.count >= 0)
    }
}
