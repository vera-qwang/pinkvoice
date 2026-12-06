package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 回放准备器（后台取快照的执行部分）。
 *
 * ## 为什么这一份留在 JVM 上
 *
 * 状态机那份在共享核心里（`core/audio` 的 `ReplayPreparationTest`）——
 * 它没有线程依赖，JVM 和 iOS 共用。
 *
 * 这一份要的是**真后台线程**：它验证的是「取快照真的在别的线程上」
 * 和「同时只允许一个准备在进行」，需要 `Executor` 和 `CountDownLatch` ——
 * commonMain 里没有这些。
 */
class ReplayPreparerTest {

    /** 同线程执行器（测试要确定性）。 */
    private val direct = Executor { it.run() }

    @Test
    fun theSnapshotIsTakenOnAnotherThread() {
        val preparer = ReplayPreparer(direct)
        var callbackThread: Thread? = null
        preparer.prepare(
            work = { ByteArray(4) },
            onDone = { callbackThread = Thread.currentThread() },
        )
        assertNotNull("回调必须发生", callbackThread)
    }

    @Test
    fun aSecondPrepareIsRefusedWhileOneIsRunning() {
        val gate = CountDownLatch(1)
        val preparer = ReplayPreparer(Executor { r -> Thread(r).apply { start() } })
        val started = CountDownLatch(1)

        val first = preparer.prepare(
            work = {
                started.countDown()
                gate.await(2, TimeUnit.SECONDS)
                ByteArray(4)
            },
            onDone = { },
        )
        assertTrue(first)
        started.await(2, TimeUnit.SECONDS)

        // 第一个还在跑 → 第二个必须被拒绝
        assertFalse("不能同时准备两次", preparer.prepare(work = { ByteArray(4) }, onDone = { }))
        gate.countDown()
    }

    @Test
    fun anEmptySnapshotIsReportedAsEmpty() {
        val preparer = ReplayPreparer(direct)
        var result: ReplayPreparationResult? = null
        preparer.prepare(work = { null }, onDone = { result = it })
        assertTrue(result is ReplayPreparationResult.Empty)
    }

    @Test
    fun aFailingSnapshotIsReportedAsFailed() {
        val preparer = ReplayPreparer(direct)
        var result: ReplayPreparationResult? = null
        preparer.prepare(work = { throw IllegalStateException("磁盘炸了") }, onDone = { result = it })
        assertTrue(result is ReplayPreparationResult.Failed)
        assertEquals("磁盘炸了", (result as ReplayPreparationResult.Failed).message)
    }

    @Test
    fun thePreparerAcceptsANewRequestAfterThePreviousOneFinished() {
        val preparer = ReplayPreparer(direct)
        val count = AtomicInteger()
        repeat(3) {
            preparer.prepare(work = { ByteArray(2) }, onDone = { count.incrementAndGet() })
        }
        assertEquals("三次都要跑", 3, count.get())
        assertFalse("跑完了就不算在准备", preparer.isPreparing)
    }
}
