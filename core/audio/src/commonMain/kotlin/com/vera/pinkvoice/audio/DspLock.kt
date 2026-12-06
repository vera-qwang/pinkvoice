package com.vera.pinkvoice.audio

/**
 * 共享核心用的**可重入**互斥锁。
 *
 * ## 为什么需要它
 *
 * `@Synchronized` 和 `kotlin.synchronized` 都是 **JVM 专有**的：
 *
 * - `kotlin.jvm.Synchronized` 自 Kotlin 2.1 起在 commonMain 里**直接编译报错**；
 * - `kotlin.synchronized(lock) { }` 只声明在 JVM 的 stdlib 里
 *   （`jvmMain/kotlin/util/Synchronized.kt`），commonMain 里没有；
 * - `kotlin.concurrent` 包里**没有** `Synchronized`
 *   —— 那一包里只有 `Volatile` 和 `atomics`。
 *
 * 而下面这几个类，采集线程写、UI 线程读，**必须有互斥**：
 * [PitchHistory]、[FormantHistory]、[SpectrogramHistory]、[VoiceQualityAnalyzer]、
 * [PcmRingBuffer]、[AudioMemoryRecorder]、[ReplayAnalysisFeed]。
 *
 * ## 语义对齐原来的 `@Synchronized`
 *
 * - **可重入**：同一个线程重复拿锁不会死锁
 *   （Android 实现用 `java.util.concurrent.locks.ReentrantLock`，
 *   iOS 实现用 `NSRecursiveLock`）。
 * - 临界区一样短（几次数组拷贝），竞争极低 —— 和 `@Synchronized` 的
 *   性能特征完全一致。
 *
 * ## 为什么不去掉锁、改成「单写者 + 快照发布」
 *
 * 那确实更「Kotlin/Native」，但要重写 7 个类的并发模型 ——
 * 而这些类的并发语义是**真机踩坑换来的**（回放与采集同时改环形缓冲、
 * 采集线程推进到一半被 UI 线程清零……）。
 *
 * 先把锁**原样**搬过来（行为逐位不变），把并发模型的重构留到
 * 有实测数据再说。这也是为什么这里的实现刻意保持「一把锁管一个对象」，
 * 而不是搞一个全局锁 —— 全局锁会把两个不相干的临界区串行化。
 */
expect class DspLock() {
    /** 加锁。已持有同一把锁时（同一线程）直接返回 —— 可重入。 */
    fun lock()

    /** 解锁。 */
    fun unlock()
}

/**
 * 在锁保护下执行 [block]。
 *
 * 和 `kotlin.concurrent.withLock`（kotlinx.coroutines 里的那个）一个用法，
 * 但这里不引协程依赖 —— 核心要保持零依赖。
 *
 * [block] 里的 `return` 会从**外层函数**返回（`inline` 的非局部返回），
 * `finally` 仍然会解锁 —— 和 `@Synchronized` 的行为一致。
 */
inline fun <T> DspLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
