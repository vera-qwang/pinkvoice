package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger

/**
 * 返听线程的生命周期不变量。
 *
 * ## 这些不变量为什么重要
 *
 * 两个线程同时写同一个 `AudioTrack` → 缓冲账目被写坏 → native SIGABRT：
 *
 * ```
 * Abort message: 'releaseBuffer: mUnreleased out of range, ...'
 * ```
 *
 * Java 层抓不住，只能崩。而「什么时候可以开第二个线程」「什么时候可以释放通道」
 * 以前是靠**调用顺序**凑出来的 ——
 * 顺序一改（或者 join 超时），就出第二个线程。
 *
 * 这里把它们变成**能被单元测试直接执行**的规则，
 * 而不是「读源码找某个字符串」。
 */
class MonitorLifecycleTest {

    /**
     * 造一个「活着」的线程（由 latch 控制何时退出）。
     */
    private fun liveThread(latch: CountDownLatch): Thread =
        Thread { latch.await() }.apply { isDaemon = true; start() }

    @Test
    fun aSecondAcquireIsRefusedWhileAThreadIsAlive() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            assertNotNull("第一次应该拿到许可", lc.tryAcquire())
            lc.attach(ThreadWorkerHandle(t))
            assertTrue("有活线程", lc.hasLiveThread)

            assertNull("不能开第二个线程", lc.tryAcquire())
            assertNull("再试一次还是不行", lc.tryAcquire())
        } finally {
            latch.countDown()
            t.join(1000)
        }
    }

    @Test
    fun theChannelCannotBeReleasedUntilTheThreadHasActuallyExited() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            lc.tryAcquire()
            lc.attach(ThreadWorkerHandle(t))

            // 请求退出 —— 但线程还没退
            lc.requestExit()
            assertTrue("退出请求要能被看到", lc.exitRequested)
            assertFalse(
                "线程还没退出 → 不能释放通道",
                lc.onThreadExited(),
            )
            assertTrue("线程还在 → 仍然算有活线程", lc.hasLiveThread)
        } finally {
            latch.countDown()
            t.join(1000)
        }
    }

    @Test
    fun aNewThreadIsAllowedOnlyAfterTheOldOneHasExited() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        lc.tryAcquire()
        lc.attach(ThreadWorkerHandle(t))

        // 线程还没退 → 不能开新的
        lc.requestExit()
        assertFalse(lc.onThreadExited())
        assertNull("旧线程还活着就不许开新的", lc.tryAcquire())

        // 让它真的退出
        latch.countDown()
        t.join(2000)
        assertFalse("线程确实死了", t.isAlive)

        assertTrue("线程退干净了才能释放通道", lc.onThreadExited())
        assertFalse("释放之后就没有活线程了", lc.hasLiveThread)
        assertNotNull("现在可以开新的了", lc.tryAcquire())
    }

    @Test
    fun exitingIsReportedOnlyOnce() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        lc.tryAcquire()
        lc.attach(ThreadWorkerHandle(t))
        latch.countDown()
        t.join(2000)

        assertTrue("第一次应该报告退出", lc.onThreadExited())
        assertFalse("没有线程可退时不能报告退出", lc.onThreadExited())
    }

    @Test
    fun aFreshLifecycleHasNoLiveThread() {
        val lc = MonitorLifecycle()
        assertFalse(lc.hasLiveThread)
        assertFalse("没有线程 → 不能释放通道", lc.onThreadExited())
        assertNotNull(lc.tryAcquire())
    }

    @Test
    fun onlyOneOfManyConcurrentAcquiresSucceeds() {
        val lc = MonitorLifecycle()
        val threads = 16
        val barrier = CyclicBarrier(threads)
        val success = AtomicInteger(0)
        val start = CountDownLatch(1)
        val workers = (0 until threads).map {
            Thread {
                start.await()
                barrier.await()
                if (lc.tryAcquire() != null) success.incrementAndGet()
            }.apply { isDaemon = true; start() }
        }
        start.countDown()
        workers.forEach { it.join(5000) }
        assertEquals("并发获取只能有一个成功", 1, success.get())
    }

    @Test
    fun anAttachedButDeadThreadDoesNotBlockAFreshAcquire() {
        // 极端情况：线程建好就退了，但没人调 onThreadExited。
        // 这时不能因为「许可还被占着」就永远开不了新线程。
        val lc = MonitorLifecycle()
        val t = Thread { }.apply { start(); join(2000) }
        lc.tryAcquire()
        lc.attach(ThreadWorkerHandle(t))
        assertFalse("线程确实死了", t.isAlive)
        assertNotNull("线程死了就该能开新的", lc.tryAcquire())
    }

    @Test
    fun everyThreadGetsItsOwnExitFlag() {
        // 「旧线程被复活」那个 native 崩溃的根源：
        // 退出标志是引擎级的全局变量，新线程一开就把它重置成 false。
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            val first = lc.tryAcquire()!!
            lc.attach(ThreadWorkerHandle(t))

            // 让第一个线程退出
            lc.requestExit()
            assertTrue("第一个会话的标志要置上", first.shouldExit)
            latch.countDown()
            t.join(2000)
            assertTrue(lc.onThreadExited())

            // 开第二个线程 —— 它的标志必须是**干净的**
            val second = lc.tryAcquire()!!
            assertFalse("新会话不能继承上一个的退出标志", second.shouldExit)
            assertTrue("旧会话的标志要保持 true（不能被新线程重置）", first.shouldExit)
        } finally {
            latch.countDown()
            t.join(1000)
        }
    }
}
