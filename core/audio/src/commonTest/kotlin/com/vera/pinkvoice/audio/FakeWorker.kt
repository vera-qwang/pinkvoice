package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile

/**
 * 测试用的假「后台工作单元」。
 *
 * ## 为什么不起真线程
 *
 * [MonitorLifecycle] 只依赖 [WorkerHandle] 这个接口，所以测试**不需要真的起线程**
 * —— 用一个布尔标志表示「活着」就够了。
 *
 * 好处有三个：
 * 1. **跨平台**：不依赖 `java.lang.Thread`，JVM 和 iOS 上跑的是同一份测试；
 * 2. **完全确定**：不用 latch 也不用 sleep，不会偶发红；
 * 3. **快**：没有线程调度开销。
 *
 * 真线程的那部分（并发抢许可）留在 Android 侧的
 * `MonitorLifecycleConcurrencyTest` —— 那个用例就是要测真并发。
 */
class FakeWorker(startAlive: Boolean = true) : WorkerHandle {

    /** 线程是不是还活着。 */
    @Volatile
    private var alive: Boolean = startAlive

    /** 模拟线程退出。 */
    fun exit() {
        alive = false
    }

    /** 模拟线程还没启动（`Thread.State.NEW` 那个窗口）。 */
    fun markNotStarted() {
        alive = true
    }

    override fun isAlive(): Boolean = alive

    override fun join(timeoutMs: Long) {
        // 假线程不会自己退 —— 测试要显式调 [exit]。
    }
}
