package com.vera.pinkvoice.audio

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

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
 *
 * ## 这一份是跨平台的
 *
 * 状态机本身没有线程依赖（后台取快照的那部分在
 * `apps/android` 的 `ReplayPreparerTest` 里，它要用 `Executor`）。
 * 所以状态机这份测试放在共享核心里，JVM 和 iOS 上跑的是同一份。
 */
class ReplayPreparationTest {

    @Test
    fun onlyOnePreparationCanBeInFlight() {
        val p = ReplayPreparation()
        val t1 = p.begin()
        assertTrue(t1 != 0L, "第一次应该拿到代号")
        assertEquals(ReplayPreparation.State.PREPARING, p.currentState)

        val t2 = p.begin()
        assertEquals(0L, t2, "第二次必须被拒绝")
        assertEquals(ReplayPreparation.State.PREPARING, p.currentState)
    }

    @Test
    fun aCancelledPreparationThrowsItsSnapshotAway() {
        val p = ReplayPreparation()
        val ticket = p.begin()

        // 用户按了停止
        p.cancel()

        // 后台准备这时候才回来 —— 必须被丢掉
        assertFalse(p.complete(ticket), "作废的快照不能被接受")
        assertEquals(ReplayPreparation.State.IDLE, p.currentState)
        assertFalse(p.startPlaying(), "没准备好就不能播")
    }

    @Test
    fun aStaleFailureIsAlsoDiscarded() {
        val p = ReplayPreparation()
        val ticket = p.begin()
        p.cancel()
        assertFalse(p.fail(ticket, "还没录到声音"), "作废的失败不该提示用户")
        assertNull(p.failureReason)
    }

    @Test
    fun aFreshPreparationCanStartAfterACancel() {
        val p = ReplayPreparation()
        val t1 = p.begin()
        p.cancel()
        val t2 = p.begin()
        assertTrue(t2 != 0L, "取消之后要能重新开始")
        assertTrue(t2 != t1, "代号必须变了（否则旧回调会混进来）")
    }

    @Test
    fun playingRequiresAReadySnapshot() {
        val p = ReplayPreparation()
        assertFalse(p.startPlaying(), "没准备就不能播")

        val ticket = p.begin()
        assertFalse(p.startPlaying(), "还没准备好就不能播")
        assertTrue(p.complete(ticket))
        assertEquals(ReplayPreparation.State.READY, p.currentState)
        assertTrue(p.startPlaying(), "准备好就能播")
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
}
