package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger

/**
 * 返听线程许可的**真并发**竞争。
 *
 * ## 为什么这一条留在 JVM 上
 *
 * 其余的生命周期不变量在 `core/audio` 的 `MonitorLifecycleTest` 里 ——
 * 那里用假的 worker（[FakeWorker]），不依赖线程原语，JVM 和 iOS 共用一份。
 *
 * 但这一条要的就是**真并发**：16 个线程同时抢许可，
 * 必须只有一个成功。它需要 `CyclicBarrier`（让所有线程真的同时起跑）
 * 和真线程 —— commonMain 里没有这些，所以只能留在 JVM 上。
 *
 * ## 为什么这个不变量重要
 *
 * 两个线程同时写同一个 `AudioTrack` → 缓冲账目被写坏 → native SIGABRT。
 * 许可只让一个线程拿到，就是防这个的。
 */
class MonitorLifecycleConcurrencyTest {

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
}
