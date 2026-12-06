package com.vera.pinkvoice.audio

import platform.Foundation.NSRecursiveLock

/**
 * iOS 实现：`NSRecursiveLock`。
 *
 * 选它而不是 `NSLock`：原来的 `@Synchronized` 是**可重入**的，
 * `NSRecursiveLock` 才是对应物（`NSLock` 不可重入，同线程二次加锁会死锁）。
 *
 * `NSRecursiveLock` 底层是 pthread mutex，与 Android 侧的
 * `ReentrantLock` 一样是**阻塞**的（不会像自旋锁那样烧 CPU）——
 * 这一点对音频线程很重要。
 */
actual class DspLock actual constructor() {
    private val delegate = NSRecursiveLock()

    actual fun lock() {
        delegate.lock()
    }

    actual fun unlock() {
        delegate.unlock()
    }
}
