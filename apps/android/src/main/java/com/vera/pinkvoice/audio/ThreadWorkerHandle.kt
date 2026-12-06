package com.vera.pinkvoice.audio

/**
 * Android 侧的 [WorkerHandle]：包一个 `java.lang.Thread`。
 *
 * 放在 apps/android 而不是共享核心里，是因为它**只包 JVM 的 Thread** ——
 * 共享核心那边是接口，各平台各给一份实现（iOS 那份包 DispatchQueue 任务）。
 */
class ThreadWorkerHandle(private val thread: Thread) : WorkerHandle {

    /**
     * 线程是不是真的还活着。
     *
     * 不能直接用 `Thread.isAlive`：它在**还没 start** 时也是 false，
     * 而「刚创建、还没 start」的线程同样不能被第二个线程替代。
     * 所以看状态：`NEW`（没启动）和 `TERMINATED`（已退出）都不算活着。
     */
    override fun isAlive(): Boolean {
        val st = thread.state
        return st != Thread.State.NEW && st != Thread.State.TERMINATED
    }

    override fun join(timeoutMs: Long) {
        thread.join(timeoutMs)
    }
}
