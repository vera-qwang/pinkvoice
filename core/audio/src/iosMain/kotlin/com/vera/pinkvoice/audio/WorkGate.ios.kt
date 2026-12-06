package com.vera.pinkvoice.audio

import platform.Foundation.NSCondition
import platform.Foundation.NSDate

/**
 * iOS 实现：`NSCondition`。
 *
 * `NSCondition` 自带一把锁 + 一个条件变量，正好对应 Android 的
 * `Object` monitor + `wait/notifyAll`：
 *
 * - [locked] → `lock()` / `unlock()`
 * - [await] → `waitUntilDate(...)`（带超时，对应 `wait(timeout)`）
 * - [wakeAll] → `broadcast()`（对应 `notifyAll()`）
 *
 * 注意 [await] **必须**在持锁时调用 —— `NSCondition` 也是这么要求的，
 * 和 Android 的 `wait()` 一样。
 */
actual class WorkGate actual constructor() {

    private val condition = NSCondition()

    actual fun <T> locked(block: () -> T): T {
        condition.lock()
        try {
            return block()
        } finally {
            condition.unlock()
        }
    }

    actual fun await(timeoutMs: Long): Boolean {
        // 超时时刻 = 现在 + timeout。
        //
        // 用 `timeIntervalSinceReferenceDate` 而不是 `NSDate(timeIntervalSinceNow = ...)`：
        // Kotlin/Native 的 Foundation 绑定**没有**暴露 ObjC 的
        // `initWithTimeIntervalSinceNow:`（只暴露 `timeIntervalSinceReferenceDate` 那个构造器），
        // 类方法 `+dateWithTimeIntervalSinceNow:` 也没绑出来。
        // 所以拿「当前参考时刻」加上一段时间来算截止点 —— 效果一样。
        val now = NSDate().timeIntervalSinceReferenceDate
        val deadline = NSDate(timeIntervalSinceReferenceDate = now + timeoutMs / 1000.0)
        return condition.waitUntilDate(deadline)
    }

    actual fun wakeAll() {
        condition.broadcast()
    }
}
