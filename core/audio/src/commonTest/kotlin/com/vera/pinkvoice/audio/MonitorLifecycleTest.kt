package com.vera.pinkvoice.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
 *
 * ## 为什么用假的 worker 而不是真线程
 *
 * 状态机只依赖 [WorkerHandle] 接口，所以测试**不需要真的起线程** ——
 * 用 [FakeWorker] 就够了。这样测试不依赖 JVM 的线程原语，
 * **JVM 和 iOS 上跑的是同一份**，而且完全确定（不用 latch、不用 sleep）。
 *
 * 真并发的那一条（16 个线程抢许可）在
 * `apps/android` 的 `MonitorLifecycleConcurrencyTest` 里 ——
 * 那个用例就是要测真并发，只能留在 JVM 上。
 */
class MonitorLifecycleTest {

    @Test
    fun aSecondAcquireIsRefusedWhileAThreadIsAlive() {
        val lc = MonitorLifecycle()
        val worker = FakeWorker()
        assertNotNull(lc.tryAcquire(), "第一次应该拿到许可")
        lc.attach(worker)
        assertTrue(lc.hasLiveThread, "有活线程")

        assertNull(lc.tryAcquire(), "不能开第二个线程")
        assertNull(lc.tryAcquire(), "再试一次还是不行")
    }

    @Test
    fun theChannelCannotBeReleasedUntilTheThreadHasActuallyExited() {
        val lc = MonitorLifecycle()
        val worker = FakeWorker()
        lc.tryAcquire()
        lc.attach(worker)

        // 请求退出 —— 但线程还没退
        lc.requestExit()
        assertTrue(lc.exitRequested, "退出请求要能被看到")
        assertFalse(lc.onThreadExited(), "线程还没退出 → 不能释放通道")
        assertTrue(lc.hasLiveThread, "线程还在 → 仍然算有活线程")
    }

    @Test
    fun aNewThreadIsAllowedOnlyAfterTheOldOneHasExited() {
        val lc = MonitorLifecycle()
        val worker = FakeWorker()
        lc.tryAcquire()
        lc.attach(worker)

        // 线程还没退 → 不能开新的
        lc.requestExit()
        assertFalse(lc.onThreadExited())
        assertNull(lc.tryAcquire(), "旧线程还活着就不许开新的")

        // 让它真的退出
        worker.exit()
        assertFalse(worker.isAlive(), "线程确实死了")

        assertTrue(lc.onThreadExited(), "线程退干净了才能释放通道")
        assertFalse(lc.hasLiveThread, "释放之后就没有活线程了")
        assertNotNull(lc.tryAcquire(), "现在可以开新的了")
    }

    @Test
    fun exitingIsReportedOnlyOnce() {
        val lc = MonitorLifecycle()
        val worker = FakeWorker()
        lc.tryAcquire()
        lc.attach(worker)
        worker.exit()

        assertTrue(lc.onThreadExited(), "第一次应该报告退出")
        assertFalse(lc.onThreadExited(), "没有线程可退时不能报告退出")
    }

    @Test
    fun aFreshLifecycleHasNoLiveThread() {
        val lc = MonitorLifecycle()
        assertFalse(lc.hasLiveThread)
        assertFalse(lc.onThreadExited(), "没有线程 → 不能释放通道")
        assertNotNull(lc.tryAcquire())
    }

    @Test
    fun anAttachedButDeadThreadDoesNotBlockAFreshAcquire() {
        // 极端情况：线程建好就退了，但没人调 onThreadExited。
        // 这时不能因为「许可还被占着」就永远开不了新线程。
        val lc = MonitorLifecycle()
        val worker = FakeWorker(startAlive = false)
        lc.tryAcquire()
        lc.attach(worker)
        assertFalse(worker.isAlive(), "线程确实死了")
        assertNotNull(lc.tryAcquire(), "线程死了就该能开新的")
    }

    @Test
    fun everyThreadGetsItsOwnExitFlag() {
        // 「旧线程被复活」那个 native 崩溃的根源：
        // 退出标志是引擎级的全局变量，新线程一开就把它重置成 false。
        val lc = MonitorLifecycle()
        val worker = FakeWorker()
        val first = lc.tryAcquire()!!
        lc.attach(worker)

        // 让第一个线程退出
        lc.requestExit()
        assertTrue(first.shouldExit, "第一个会话的标志要置上")
        worker.exit()
        assertTrue(lc.onThreadExited())

        // 开第二个线程 —— 它的标志必须是**干净的**
        val second = lc.tryAcquire()!!
        assertFalse(second.shouldExit, "新会话不能继承上一个的退出标志")
        assertTrue(first.shouldExit, "旧会话的标志要保持 true（不能被新线程重置）")
    }
}
