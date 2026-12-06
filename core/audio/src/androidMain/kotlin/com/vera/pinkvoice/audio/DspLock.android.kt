package com.vera.pinkvoice.audio

import java.util.concurrent.locks.ReentrantLock

/**
 * Android 实现：`java.util.concurrent.locks.ReentrantLock`。
 *
 * 与原来的 `@Synchronized` 语义一致 —— 都是**可重入**的互斥锁。
 */
actual class DspLock actual constructor() {
    private val delegate = ReentrantLock()

    actual fun lock() {
        delegate.lock()
    }

    actual fun unlock() {
        delegate.unlock()
    }
}
