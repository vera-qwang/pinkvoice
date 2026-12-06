package com.vera.pinkvoice.audio

/**
 * 「有活干」的等待原语（跨平台）。
 *
 * ## 关键不变量
 *
 * **检查条件**与**进入等待**必须在**同一把锁**里 ——
 * 否则会丢唤醒：
 *
 * ```
 * 线程：检查条件 → 没活干 → （准备进入 wait）
 * UI  ：挂上任务 → notify()        ← 此刻还没人在等，通知丢了
 * 线程：wait() → 睡到超时才醒
 * ```
 *
 * 结果就是回放慢了半拍才出声，甚至看起来像「按了没反应」。
 *
 * 所以本原语把锁**包在里面**：调用方在 [locked] 里做条件检查，
 * 紧接着调 [await] 等 —— 中间插不进别人。
 *
 * ## 各平台的实现
 *
 * - Android：`Object()` 的 monitor + `wait()` / `notifyAll()`
 * - iOS：`NSCondition`（自带锁 + 条件变量）
 */
expect class WorkGate() {

    /**
     * 在本原语的锁里执行 [block]。
     *
     * [block] 内部可以调 [await] / [wakeAll]（那两件必须在锁里做）。
     */
    fun <T> locked(block: () -> T): T

    /**
     * 等一个新活（最多 [timeoutMs] 毫秒）。
     *
     * **必须在 [locked] 里面调用。**
     *
     * @return true = 被唤醒了；false = 超时（或者被中断）。
     */
    fun await(timeoutMs: Long): Boolean

    /**
     * 唤醒所有等待者。
     *
     * **必须在 [locked] 里面调用。**
     */
    fun wakeAll()
}
