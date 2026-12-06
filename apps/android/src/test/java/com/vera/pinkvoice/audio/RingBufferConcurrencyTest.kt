package com.vera.pinkvoice.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 环形缓冲的并发压测。
 *
 * ## 为什么这个环需要并发测试
 *
 * 类注释里写的是「单生产者单消费者」，但 **`clear()` 是 UI 线程调的**
 * （回放开始/结束时清空实时缓冲，见 [VoiceEngine.toggleReplay]）。
 * 它把 head/tail/size 归零的那一刻，采集线程正在写、返听线程正在读。
 *
 * 没有同步的时候，撞上的后果是：
 *
 * - `size` 被算成负数 → `read()` 返回负数 → `head` 变成越界值
 * - 下一次读直接 `ArrayIndexOutOfBoundsException`（返听线程退出）
 * - 或者播出错乱的数据（半截旧半截新）
 *
 * ## 这里钉住的东西
 *
 * **硬不变量**（环自己保证，测试来验）：
 *
 * - `size` 永远在 `[0, capacity]`
 * - `head` / `tail` 永远在 `[0, capacity]`
 *
 * 观察者用 [PcmRingBuffer.snapshot] 取**一致性快照**
 * （取快照和改状态用的是同一把锁），所以只要有任何一次状态越界，
 * 压测期间的高频观察基本不可能错过。
 */
class RingBufferConcurrencyTest {

    /** 压测时长（毫秒）。够长才能撞上竞态，又不至于拖慢测试。 */
    private val stressMs = 800L

    @Test
    fun concurrentWriteReadClearKeepsInvariants() {
        val capacity = 4096
        val ring = PcmRingBuffer(capacity)
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(5)

        fun guard(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        /** 检查一次快照是否满足硬不变量。 */
        fun checkInvariants(where: String) {
            val s = ring.snapshot()
            assertTrue(
                "$where：size 必须在 [0, $capacity] 之间，实际 ${s.size}",
                s.size >= 0 && s.size <= capacity,
            )
            assertTrue(
                "$where：head 必须在 [0, $capacity] 之间，实际 ${s.head}",
                s.head >= 0 && s.head <= capacity,
            )
            assertTrue(
                "$where：tail 必须在 [0, $capacity] 之间，实际 ${s.tail}",
                s.tail >= 0 && s.tail <= capacity,
            )
        }

        // 采集线程：写。**两个**写线程 —— 竞态窗口就那么几个指令，
        // 线程多一点、撞得狠一点，才撞得出问题。
        val writers = (0 until 2).map { w ->
            thread(name = "ring-writer-$w") {
                start.await()
                guard {
                    val src = ByteArray(4096) { (it % 251).toByte() }
                    var off = 0
                    while (!stop.get()) {
                        // 长度和起点都变，覆盖"不满块写"和"跨容量回绕"。
                        val len = 1 + (off % 1024)
                        val n = ring.write(src, off % 2048, len)
                        off = (off + n + 1) % 2048
                        checkInvariants("写入后")
                    }
                }
                finished.countDown()
            }
        }

        // 返听线程：读。
        val readers = (0 until 2).map { r ->
            thread(name = "ring-reader-$r") {
                start.await()
                guard {
                    val dst = ByteArray(2048)
                    while (!stop.get()) {
                        val n = ring.read(dst, 0, dst.size)
                        assertTrue("读出的字节数不该为负，实际 $n", n >= 0)
                        assertTrue("读出的字节数不该超过请求量，实际 $n", n <= dst.size)
                        checkInvariants("读出后")
                    }
                }
                finished.countDown()
            }
        }

        // UI 线程：清空（回放开始/结束）。
        val clearer = thread(name = "ring-clearer") {
            start.await()
            guard {
                while (!stop.get()) {
                    ring.clear()
                    checkInvariants("清空后")
                }
            }
            finished.countDown()
        }

        start.countDown()
        // 主线程当前观察者：高频取快照，盯住不变量。
        val deadline = System.currentTimeMillis() + stressMs
        while (System.currentTimeMillis() < deadline) {
            checkInvariants("观察中")
        }
        stop.set(true)
        assertTrue("所有线程都要按时退出", finished.await(5, TimeUnit.SECONDS))
        (writers + readers + clearer).forEach { it.join() }

        // 线程里的断言失败要原样带出来，不能只剩一个"有异常"。
        failure.get()?.let {
            throw AssertionError("并发读写清空过程中抛了异常：$it", it)
        }
        checkInvariants("压测结束后")
    }

    /**
     * 清空和读写撞在一起时，读出来的字节数不能是负数。
     *
     * 旧实现（没有锁）：`clear()` 把 size 归零的同时，
     * 读线程算出 `n = minOf(len, size)` 可能是负数，
     * 接着 `head = (head + n) % capacity` 让 head 变成负值 → 下一次读越界。
     */
    @Test
    fun clearRacingWithReadNeverYieldsNegativeCount() {
        val ring = PcmRingBuffer(1024)
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val threads = mutableListOf<Thread>()

        // 每个子线程自己兜异常 —— 外层的 catch 抓不到别的线程的异常。
        fun spawn(name: String, block: () -> Unit) {
            threads.add(Thread {
                start.await()
                try {
                    block()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            })
        }

        val src = ByteArray(64) { 7 }
        val dst = ByteArray(64)
        repeat(2) {
            spawn("w") { while (!stop.get()) ring.write(src, 0, src.size) }
            spawn("r") { while (!stop.get()) ring.read(dst, 0, dst.size) }
            spawn("c") { while (!stop.get()) ring.clear() }
        }
        threads.forEach { it.start() }
        start.countDown()
        Thread.sleep(stressMs)
        stop.set(true)
        threads.forEach { it.join(2000) }

        failure.get()?.let {
            throw AssertionError("并发读写清空不能抛异常：$it", it)
        }
    }
}
