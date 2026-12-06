package com.vera.pinkvoice.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 返听线程的信号量。
 *
 * 它防的是**丢唤醒**：任务派下去的时候线程还没进入等待，
 * 通知就丢了 → 回放慢半拍才出声，甚至像"按了没反应"。
 */
class MonitorSignalTest {

    @Test
    fun hasWorkReturnsImmediately() {
        val sig = MonitorSignal()
        val t0 = System.currentTimeMillis()
        assertTrue(sig.awaitWork(true))
        // 不该等
        assertTrue("不该等待", System.currentTimeMillis() - t0 < 50)
    }

    /** 没人派活 → 等到超时。 */
    @Test
    fun waitsWhenNoWork() {
        val sig = MonitorSignal()
        val t0 = System.currentTimeMillis()
        sig.awaitWork(false)
        val waited = System.currentTimeMillis() - t0
        assertTrue("应该等了一会儿，实际 ${waited}ms", waited >= 150)
    }

    /**
     * 核心用例：**不丢唤醒**。
     *
     * 线程已经决定要等，但还没进 wait —— 这时派活。
     * 代号机制必须让线程立刻醒，而不是睡满 200 ms。
     *
     * ## 断言为什么只能量时间
     *
     * `awaitWork()` **超时也是返回 true**（只有 `InterruptedException` 才返回 false），
     * 所以拿返回值判断"有没有被唤醒"是**恒真**的 —— 什么都验证不了。
     *
     * 真正能区分"被唤醒"和"睡满超时"的是**耗时**：
     * 从派活（signal）到等待方退出，必须远小于 200 ms 的等待超时。
     *
     * ## 这条用例原来根本没在测
     *
     * 派活的那个内层线程**从来没被 start()**：
     * - `latch.countDown()` 永远不会发生 → 每轮循环白等 2 秒超时，
     *   50 轮 = 100 秒；
     * - 而断言又是恒真的，等于什么都没验证。
     */
    @Test
    fun doesNotMissSignalSentJustBeforeWait() {
        repeat(50) { round ->
            val sig = MonitorSignal()
            val latch = CountDownLatch(1)
            /** 等待方进入 awaitWork 的时刻。 */
            val enteredAt = AtomicLong(0)
            /** 派活的时刻。 */
            val signalAt = AtomicLong(0)
            /** 等待方退出的时刻。 */
            val exitAt = AtomicLong(0)

            val t = Thread {
                // 先读代号（模拟"检查条件"），再进等待
                val ready = CountDownLatch(1)
                // 让主线程在"检查完、还没等"的窗口里派活
                Thread {
                    ready.await()
                    // 等等待方**确实进了** awaitWork 再派活：
                    // 派得太早（等待方还没读代号）不算丢唤醒，
                    // 那是"活还没派出去"的另一种情况。
                    while (enteredAt.get() == 0L) {
                        Thread.yield()
                    }
                    // 故意留个窗口：此刻等待方正在读代号 → 进 wait
                    Thread.sleep(2)
                    signalAt.set(System.nanoTime())
                    sig.signal()
                    latch.countDown()
                }.start() // ← 原来漏了这一句：派活线程从没跑起来
                ready.countDown()
                enteredAt.set(System.nanoTime())
                sig.awaitWork(false)
                exitAt.set(System.nanoTime())
            }
            t.start()
            assertTrue("第 $round 次：派活应该在超时前完成", latch.await(2, TimeUnit.SECONDS))
            t.join(1000)

            assertFalse("第 $round 次：线程还活着（说明还在等）", t.isAlive)
            // 关键断言：不是"睡满 200 ms 超时"才醒。
            val elapsedMs = (exitAt.get() - signalAt.get()) / 1_000_000.0
            assertTrue(
                "第 $round 次：等待方应该立刻被唤醒，实际用了 ${"%.1f".format(elapsedMs)}ms",
                elapsedMs < 150.0,
            )
        }
    }

    /** 派活之后，等待方要能立刻拿到"有活"的信号。 */
    @Test
    fun signalWakesWaiter() {
        val sig = MonitorSignal()
        val wokeAt = AtomicLong(0)
        val t = Thread {
            sig.awaitWork(false)
            wokeAt.set(System.nanoTime())
        }
        t.start()
        Thread.sleep(30)
        assertTrue("还没 signal，不该醒", wokeAt.get() == 0L)

        sig.signal()
        t.join(1000)
        assertTrue("signal 之后应该醒了", wokeAt.get() != 0L)
    }

    /** 多次派活不会让等待方漏掉。 */
    @Test
    fun multipleSignalsAreSafe() {
        val sig = MonitorSignal()
        val t = Thread { repeat(3) { sig.awaitWork(false) } }
        t.start()
        repeat(3) {
            Thread.sleep(10)
            sig.signal()
        }
        t.join(2000)
        assertFalse("线程应该结束了", t.isAlive)
    }
}
