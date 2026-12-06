package com.vera.pinkvoice.audio

/**
 * 一个「后台工作单元」的平台抽象。
 *
 * ## 为什么要有它
 *
 * 返听线程的生命周期状态机（[MonitorLifecycle]）要回答三个问题：
 *
 * 1. 它还活着吗？（没启动也算「活着」—— 那个窗口里不能开第二个）
 * 2. 等它结束，最多等多久？
 *
 * 这两个问题在 Android 上是 `java.lang.Thread` 的 `isAlive()` / `join()`，
 * 在 iOS 上是 `DispatchQueue` 任务 + 一个「我退出了」标志 ——
 * **没有共同类型**。所以这里抽一层接口，各平台各给一份实现，
 * 而状态机本身（以及它的 20 条单测）留在共享核心里。
 *
 * ## 各平台的实现
 *
 * - Android：`apps/android` 的 `ThreadWorkerHandle`（包 `java.lang.Thread`）
 * - iOS：包一个 `DispatchQueue` 任务 + `AtomicBoolean` 退出标志
 */
interface WorkerHandle {

    /**
     * 它还「活着」吗？
     *
     * ## 「活着」的判定
     *
     * **刚创建、还没启动**也算活着 —— 那个窗口里如果开第二个线程，
     * 两个线程会同时往同一个 `AudioTrack` 里写，缓冲账目会被写坏
     * （native SIGABRT，Java 层抓不住）。
     *
     * Android 侧对应 `Thread.State` 不是 `NEW` 也不是 `TERMINATED`。
     */
    fun isAlive(): Boolean

    /**
     * 等它结束（最多 [timeoutMs] 毫秒）。
     *
     * 超时**不算失败** —— 调用方还要再问一次 [isAlive] 才知道它到底退没退。
     */
    fun join(timeoutMs: Long)
}
