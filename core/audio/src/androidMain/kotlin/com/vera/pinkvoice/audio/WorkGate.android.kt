package com.vera.pinkvoice.audio

/**
 * Android 实现：`Object()` 的 monitor + `wait()` / `notifyAll()`。
 *
 * 这就是原来 `MonitorSignal` 的写法 —— 语义逐字保留，
 * 只是把「锁 + 条件变量」这对东西包成了一个可跨平台的对象。
 */
actual class WorkGate actual constructor() {

    private val monitor = Object()

    actual fun <T> locked(block: () -> T): T = synchronized(monitor, block)

    actual fun await(timeoutMs: Long): Boolean {
        return try {
            monitor.wait(timeoutMs)
            true
        } catch (_: InterruptedException) {
            false
        }
    }

    actual fun wakeAll() {
        monitor.notifyAll()
    }
}
