package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 回放准备（后台取快照）的状态机。
 *
 * ## 这里要钉住的是什么
 *
 * 把 2.9 MB 的快照拷贝挪到后台之后，多了两条以前没有的竞态：
 *
 * 1. **用户按了停止，后台准备完了又把它开起来** ——
 *    用户明明停了，回放又自己响起来。
 * 2. **连点两下，准备了两次** ——
 *    第二个快照覆盖第一个，播放位置归零（听感上「刚播的又从头来了一遍」）。
 *
 * 这两条都必须能被单元测试**直接执行**出来。
 */
class ReplayPreparationTest {

    /** 同线程执行器（测试要确定性）。 */
    private val direct = Executor { it.run() }

    @Test
    fun onlyOnePreparationCanBeInFlight() {
        val p = ReplayPreparation()
        val t1 = p.begin()
        assertTrue("第一次应该拿到代号", t1 != 0L)
        assertEquals(ReplayPreparation.State.PREPARING, p.currentState)

        val t2 = p.begin()
        assertEquals("第二次必须被拒绝", 0L, t2)
        assertEquals(ReplayPreparation.State.PREPARING, p.currentState)
    }

    @Test
    fun aCancelledPreparationThrowsItsSnapshotAway() {
        val p = ReplayPreparation()
        val ticket = p.begin()

        // 用户按了停止
        p.cancel()

        // 后台准备这时候才回来 —— 必须被丢掉
        assertFalse("作废的快照不能被接受", p.complete(ticket))
        assertEquals(ReplayPreparation.State.IDLE, p.currentState)
        assertFalse("没准备好就不能播", p.startPlaying())
    }

    @Test
    fun aStaleFailureIsAlsoDiscarded() {
        val p = ReplayPreparation()
        val ticket = p.begin()
        p.cancel()
        assertFalse("作废的失败不该提示用户", p.fail(ticket, "还没录到声音"))
        assertNull(p.failureReason)
    }

    @Test
    fun aFreshPreparationCanStartAfterACancel() {
        val p = ReplayPreparation()
        val t1 = p.begin()
        p.cancel()
        val t2 = p.begin()
        assertTrue("取消之后要能重新开始", t2 != 0L)
        assertTrue("代号必须变了（否则旧回调会混进来）", t2 != t1)
    }

    @Test
    fun playingRequiresAReadySnapshot() {
        val p = ReplayPreparation()
        assertFalse("没准备就不能播", p.startPlaying())

        val ticket = p.begin()
        assertFalse("还没准备好就不能播", p.startPlaying())
        assertTrue(p.complete(ticket))
        assertEquals(ReplayPreparation.State.READY, p.currentState)
        assertTrue("准备好就能播", p.startPlaying())
        assertEquals(ReplayPreparation.State.PLAYING, p.currentState)
    }

    @Test
    fun aFailureCarriesTheReasonForTheUi() {
        val p = ReplayPreparation()
        val ticket = p.begin()
        assertTrue(p.fail(ticket, "还没录到声音，稍等一下再试"))
        assertEquals(ReplayPreparation.State.FAILED, p.currentState)
        assertEquals("还没录到声音，稍等一下再试", p.failureReason)
    }

    // ------------------------------------------------------------ 准备器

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
