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
 * 播放通道（AudioTrack）的生命周期不变量。
 *
 * ## 真机上的 native 崩溃
 *
 * ```
 * Abort message: 'releaseBuffer: mUnreleased out of range,
 *   !(stepCount:176 <= mUnreleased:16 <= mFrameCount:7696), BufferSizeInFrames:7696'
 * signal 6 (SIGABRT) at AudioTrack::write
 * ```
 *
 * 两个成因：
 *
 * 1. **别的线程在 `write()` 还在飞的时候改通道状态**
 *    （`track.pause()` / `track.stop()` / `track.release()`）
 *    → AudioTrack 的缓冲账目被踩坏 → native SIGABRT
 *    （Java 层抓不住，只能崩）
 *
 * 2. **两个线程同时写同一个通道**
 *    → 账目一样会被写坏
 *
 * 第 2 条有两个来源：
 * - `stopMonitorThread()` 原来把还活着的线程的引用丢掉
 *   （`monitorThread = null`），下一次回放就**又开了一个线程**。
 * - 退出标志原来是**引擎级的一个全局变量**，
 *   而 `startMonitorThread()` 每次开线程都会把它重置成 false ——
 *   上一个 join 超时还活着的线程读到 false 就"复活"了，
 *   于是新旧两个线程同时写同一个通道。
 *
 * ## 这里要钉住的东西
 *
 * - 通道状态的修改**只在监听线程里**做
 * - 监听线程**只有一个** —— 上一个没退出就不开新的
 * - 通道**只在监听线程真的退出之后**才释放
 * - 退出标志**每个线程各一份**（会话对象），不是引擎级的全局标志
 *
 * ## 为什么这里**不读源码**
 *
 * 以前这个文件是「读 `VoiceEngine.kt` 的源码文本，然后 `contains(".pause()")`」
 * —— 那种测试只能证明「源码里出现过某个字符串」，
 * **完全不能证明线程安全**，而且任何重构都会让它误报
 * （比如把 `monitorThread` 换成状态机，它就红了，
 *   可行为其实一点没变）。
 *
 * 现在这四条不变量都由 [MonitorLifecycle] 表达，
 * 这里是**用真线程把它们跑出来**：
 * 申请许可 → 起线程 → 请求退出 → 线程真的退出 → 才允许释放/重开。
 */
class TrackLifecycleTest {

    /**
     * 造一个「活着」的线程（由 latch 控制何时退出）。
     *
     * 真的线程，不是假的 —— 「线程到底退没退」正是要验的东西。
     */
    private fun liveThread(latch: CountDownLatch): Thread =
        Thread { latch.await() }.apply { isDaemon = true; start() }

    /**
     * 同一时刻只有一个返听线程。
     *
     * 第二个申请必须失败 —— 否则会开出第二个线程写同一个通道。
     */
    @Test
    fun onlyOneMonitorThreadAtATime() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            assertNotNull("第一个线程应该能开", lc.tryAcquire())
            lc.attach(ThreadWorkerHandle(t))
            assertTrue("引擎应该认为有活线程", lc.hasLiveThread)

            assertNull("不能开第二个线程", lc.tryAcquire())
            assertNull("再试一次还是不行", lc.tryAcquire())
        } finally {
            latch.countDown()
            t.join(2000)
        }
    }

    /**
     * 线程没真退出，就**不能**释放通道。
     *
     * 释放一个正被 `write()` 使用的 AudioTrack 会 native 崩溃。
     * 「请求退出」和「可以释放」必须是两件事。
     */
    @Test
    fun theChannelIsOnlyReleasedAfterTheThreadReallyExited() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            lc.tryAcquire()
            lc.attach(ThreadWorkerHandle(t))

            // 请求退出 —— 线程还没退
            lc.requestExit()
            assertTrue("退出请求要能被看到", lc.exitRequested)
            assertFalse(
                "线程还没退出 → 通道不能释放",
                lc.onThreadExited(),
            )
            assertTrue("线程还在 → 引擎仍然认为有活线程", lc.hasLiveThread)
        } finally {
            latch.countDown()
            t.join(2000)
        }
    }

    /**
     * 旧线程没死，就不许开新的。
     */
    @Test
    fun aNewThreadIsNotStartedWhileTheOldOneLives() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            lc.tryAcquire()
            lc.attach(ThreadWorkerHandle(t))

            lc.requestExit()
            assertFalse(lc.onThreadExited())
            assertNull("旧线程还活着 → 不许开新的", lc.tryAcquire())

            // 让它真的退出
            latch.countDown()
            t.join(2000)
            assertFalse("线程确实死了", t.isAlive)

            assertTrue("线程退干净了 → 通道可以释放了", lc.onThreadExited())
            assertFalse("释放之后没有活线程了", lc.hasLiveThread)
            assertNotNull("现在可以开新的了", lc.tryAcquire())
        } finally {
            latch.countDown()
            t.join(2000)
        }
    }

    /**
     * 并发申请只能有一个成功。
     *
     * 「同一时刻只有一个线程」这条不变量在**竞态**下也必须成立 ——
     * 顺序对了不代表并发下也对。
     */
    @Test
    fun concurrentAcquiresOnlyOneWins() {
        val lc = MonitorLifecycle()
        val n = 16
        val barrier = CyclicBarrier(n)
        val start = CountDownLatch(1)
        val wins = AtomicInteger(0)
        val workers = (0 until n).map {
            Thread {
                start.await()
                barrier.await()
                if (lc.tryAcquire() != null) wins.incrementAndGet()
            }.apply { isDaemon = true; start() }
        }
        start.countDown()
        workers.forEach { it.join(5000) }
        assertEquals("并发申请只能有一个成功", 1, wins.get())
    }

    /**
     * 退出标志**每个线程各一份**。
     *
     * 这是「旧线程被复活」那个 native 崩溃的根源：
     * 标志是引擎级的全局变量，新线程一开就把它重置成 false，
     * 上一个 join 超时还活着的线程就"复活"了 ——
     * 于是新旧两个线程同时写同一个通道。
     */
    @Test
    fun everyThreadHasItsOwnExitFlag() {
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
            t.join(2000)
        }
    }

    /**
     * join 超时、线程还没死，但后来确实死了 → 还能再开一个。
     *
     * 「许可被占着」不能变成永久性的死锁。
     */
    @Test
    fun aThreadThatDiesLateDoesNotBlockTheNextStartForever() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            lc.tryAcquire()
            lc.attach(ThreadWorkerHandle(t))

            // 模拟 join 超时：线程还活着
            lc.joinCurrent(50)
            assertTrue("线程还活着", t.isAlive)
            assertNull("还活着就不许开新的", lc.tryAcquire())

            // 后来它自己退了
            latch.countDown()
            t.join(2000)
            assertFalse(t.isAlive)
            assertTrue("线程退了 → 通道可以释放", lc.onThreadExited())
            assertNotNull("可以开新的了", lc.tryAcquire())
        } finally {
            latch.countDown()
            t.join(2000)
        }
    }

    /**
     * 「静默失效」必须能被上层发现。
     *
     * 以前 `syncMonitorThread()` 没有返回值，调用方不知道
     * 「界面显示在返听，实际上一颗音频都没出去」。
     * 现在它返回 Boolean，而「能不能开线程」由 [MonitorLifecycle] 说了算 ——
     * 拿不到许可就是 false。
     */
    @Test
    fun aSilentFailureIsVisibleToTheCaller() {
        val lc = MonitorLifecycle()
        val latch = CountDownLatch(1)
        val t = liveThread(latch)
        try {
            lc.tryAcquire()
            lc.attach(ThreadWorkerHandle(t))
            // 拿不到许可 → 上层必须能知道「现在没有真的在返听」
            assertNull("拿不到许可", lc.tryAcquire())
        } finally {
            latch.countDown()
            t.join(2000)
        }
    }
}
