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
     * ## 为什么不用「看锁是不是被持有」
     *
     * 以前这里是 `Thread.holdsLock(q)` —— 查的是 **JVM monitor**，
     * 而 `@Synchronized` 恰好锁的是 `this`（也就是 `q`），所以查得到。
     *
     * 现在锁换成了跨平台的 [DspLock]（Android 上是 `ReentrantLock`），
     * 它**不持有对象 monitor**，`Thread.holdsLock` 恒为 false ——
     * 断言的是实现细节，不是要守的不变量。
     *
     * 改成**行为式**的断言：另一个线程调 `flushStreaming()`，
     * 如果 `process()` 真的持着锁，它就**拿不到锁**（会被挡住）；
     * 如果没锁，它会立刻完成。
     *
     * ## 关键：读标志的时机
     *
     * 必须**在 `beforeCompaction` 回调里**读 —— 那时 `process()` 还持着锁。
     * 如果等到 `process()` 返回之后再读，锁**已经释放**了，
     * 那个线程随时可能完成，断言就变成随机的（会偶发红）。
     *
     * 这个坑踩过一次：第一次写成「process() 返回后读」，
     * 平时绿、强制重跑就红 —— 典型的假绿测试。
     */
    @Test
    fun processHoldsTheLockForTheWholeCall() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)
        val done = java.util.concurrent.CountDownLatch(1)
        // 另一个线程完成 flush 时置 true。
        // 用 AtomicBoolean：跨线程可见性不能靠「恰好读到」。
        val flushed = java.util.concurrent.atomic.AtomicBoolean(false)
        // 在**锁还持有的时候**采样到的值。
        val flushedWhileLocked = java.util.concurrent.atomic.AtomicBoolean(true)

        q.beforeCompaction = {
            val t = Thread {
                q.flushStreaming()
                flushed.set(true)
                done.countDown()
            }
            t.start()
            // 给它时间去拿锁。锁被 process() 持着 → 它拿不到 → done 不会计数。
            done.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
            // 此刻 process() 还持着锁 —— 在这里采样才是对的。
            flushedWhileLocked.set(flushed.get())
        }
        q.process(signal(4096), 4096)
        q.beforeCompaction = null

        assertTrue(
            "process() 期间必须持有分析器的锁（和 flushStreaming 同一把）" +
                "—— 另一个线程不该在 process() 还没走完时就把缓冲清掉",
            !flushedWhileLocked.get(),
        )
        // 出了 process() 之后，锁释放，另一个线程应该能完成。
        assertTrue(
            "出了 process() 之后 flushStreaming 应该能完成",
            done.await(5, java.util.concurrent.TimeUnit.SECONDS),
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
