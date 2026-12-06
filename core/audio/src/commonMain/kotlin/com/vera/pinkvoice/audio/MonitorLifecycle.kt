package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile

/**
 * 返听线程的生命周期状态机。
 *
 * ## 为什么要有它
 *
 * 返听线程拿着 `AudioTrack` 往里写。两个线程同时写同一个通道，
 * 缓冲账目会被写坏 → native SIGABRT（Java 层抓不住，只能崩）：
 *
 * ```
 * Abort message: 'releaseBuffer: mUnreleased out of range, ...'
 * ```
 *
 * 以前这条不变量是靠**调用顺序**凑出来的：先 `join(500)`，
 * 再看 `isAlive`，再决定要不要开新的。顺序一改（或者 join 超时），
 * 就开出第二个线程。
 *
 * 现在这三条不变量**写成了一个可单测的类**：
 *
 * 1. **同一时刻只有一个返听线程** —— [tryAcquire] 拿不到许可就不给开。
 * 2. **线程没真退出就不释放通道** —— [onThreadExited] 在线程还活着时返回 false。
 * 3. **旧线程还活着就不许开新的** —— 同 1。
 *
 * ## 为什么不用「读源码做字符串匹配」来守
 *
 * 那种测试只能证明「源码里出现过某个字符串」，
 * 任何重构都会让它误报，而它**完全不能证明线程安全**。
 * 这里的三条不变量都能被单元测试**直接执行**出来。
 *
 * ## 跨平台
 *
 * 「线程还活着吗」「等它结束」这两个问题，Android 是 `Thread` 的
 * `isAlive()` / `join()`，iOS 是 `DispatchQueue` 任务 + 退出标志 ——
 * 没有共同类型。所以由 [WorkerHandle] 提供，
 * 而**状态机本身**（以及它的单测）留在共享核心里，两端共用。
 */
class MonitorLifecycle {

    /**
     * 一次返听线程的**会话**。
     *
     * ## 为什么退出标志必须是每个线程各一份
     *
     * 原来退出标志是**引擎级的一个全局变量**，
     * 而每次开线程都会把它重置成 false。
     * 上一个线程 join 超时还活着的话，它读到的标志又变回 false ——
     * **旧线程被"复活"**，而新线程也开了 → 两个线程写同一个 AudioTrack →
     * 缓冲账目被写坏 → native 崩溃。
     *
     * 每个线程一份标志，"让这个线程退出"就只影响这个线程。
     */
    class Session {
        /** 让**本线程**退出的标志。写线程立刻能读到，所以是 volatile。 */
        @Volatile
        var shouldExit = false
    }

    /**
     * 拿到的线程（用来判断它是不是还活着）。
     *
     * null = 许可已经拿到、但线程还没创建（这个窗口里也**不能**开第二个）。
     */
    @Volatile
    private var worker: WorkerHandle? = null

    /** 当前会话（每个线程一份退出标志）。 */
    @Volatile
    private var session: Session? = null

    /**
     * 许可已被占用（有一个线程或一次待启动）。
     *
     * 用 volatile 而不是 `AtomicBoolean`：commonMain 里
     * `kotlin.concurrent.atomics` 是实验性的，而这里只需要一个
     * 「volatile 读 + 锁内写」的布尔标志 —— 和原来 `AtomicBoolean` 的
     * 可见性语义一致。
     */
    @Volatile
    private var acquired = false

    /** 已经请求退出（线程可能还没退）。 */
    @Volatile
    private var exitFlag = false

    /** 当前会话（没有则 null）。 */
    val currentSession: Session? get() = session

    /**
     * 当前是否有一个**活着的**返听线程。
     *
     * 许可拿到了但线程还没创建时也算「有活线程」——
     * 那个窗口里开第二个线程同样会出事。
     */
    val hasLiveThread: Boolean
        get() = acquired && (worker?.let { it.isAlive() } ?: true)

    /** 是否已经请求过退出（但线程可能还没退）。 */
    val exitRequested: Boolean get() = exitFlag

    /**
     * 拿到启动许可 + 一个**新的会话**。
     *
     * @return 新会话；**null 表示拒绝**（已经有活线程了）。
     */
    fun tryAcquire(): Session? = lock.withLock {
        if (acquired) {
            // 许可已经被占着。只有「线程确实死了」才能重新拿。
            //
            // worker 为 null = 许可拿到了但线程还没创建 ——
            // 这个窗口里也**不能**再拿一次（否则会开出第二个线程）。
            val w = worker
            if (w == null || w.isAlive()) return@withLock null
            acquired = false
            worker = null
        }
        acquired = true
        exitFlag = false
        // **每个线程一份**退出标志 —— 新会话的标志一定是干净的，
        // 不会把上一个线程的「退出请求」继承过来。
        val s = Session()
        session = s
        s
    }

    /**
     * 登记刚创建的线程。
     *
     * 必须在**创建之后立刻**调用 —— 在 [tryAcquire] 和登记之间的窗口里，
     * 线程还不存在，[hasLiveThread] 会说「有活线程」，那是保守但安全的。
     */
    fun attach(handle: WorkerHandle) = lock.withLock<Unit> {
        worker = handle
    }

    /**
     * 请求当前会话退出。
     *
     * 只置**这个会话**的标志 —— 别的线程的会话不受影响。
     * 不阻塞：线程自己看到标志就退。
     */
    fun requestExit() = lock.withLock<Unit> {
        exitFlag = true
        session?.shouldExit = true
    }

    /**
     * 等当前线程退出（最多 [timeoutMs] 毫秒）。
     */
    fun joinCurrent(timeoutMs: Long) = lock.withLock<Unit> {
        worker?.join(timeoutMs)
    }

    /**
     * 线程真的退出了吗？
     *
     * @return true = **可以**释放通道 / 开新线程了；
     *         false = 线程还没退出（**不能**释放通道）或者本来就没有线程。
     *
     * ## 关键
     *
     * 释放一个正被 `write()` 使用的 `AudioTrack` 会 native 崩溃。
     * 所以「请求退出」和「可以释放」必须是**两件事** ——
     * 这就是 [requestExit] 和 [onThreadExited] 分开的原因。
     */
    fun onThreadExited(): Boolean = lock.withLock {
        if (!acquired) return@withLock false
        val w = worker
        if (w != null && w.isAlive()) return@withLock false
        acquired = false
        worker = null
        session = null
        exitFlag = false
        true
    }

    /** 保护本类共享状态的锁。 */
    private val lock = DspLock()
}
