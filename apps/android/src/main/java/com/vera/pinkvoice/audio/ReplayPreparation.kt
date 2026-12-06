package com.vera.pinkvoice.audio

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 回放准备：把「取快照」这件重活挪出主线程。
 *
 * ## 为什么要挪
 *
 * `startReplay()` 原来在**主线程**上做两件重活：
 *
 * 1. 拷一份最多 **2.9 MB** 的快照（30 秒 @ 48 kHz PCM16）
 * 2. 创建一个 `AudioTrack`
 *
 * 最坏接近 1 秒的界面卡死 —— 用户看到的是「点了没反应」。
 *
 * ## 挪哪一部分
 *
 * **拷贝**才是大头（2.9 MB 的 memcpy + 环形缓冲的读锁），
 * 而且它是**纯计算**，挪到后台没有任何副作用。
 *
 * 建通道（`AudioTrack`）留在原地：它必须和「开始回放」在同一个
 * 状态转换里完成（否则会出现「通道建好了但快照还没准备好」的中间态），
 * 而它本身只要几毫秒。
 *
 * ## 两条竞态必须堵住
 *
 * - **用户按了停止，后台准备完了又把它开起来** ——
 *   用「代号（token）」解决：[ReplayPreparation] 每次准备发一个代号，
 *   取消时代号作废，在途的回调回来一看代号不对就丢弃。
 * - **连点两下回放，准备了两次** ——
 *   [ReplayPreparation] 只允许一个准备在进行。
 */
class ReplayPreparation {

    /** 准备的状态。 */
    enum class State {
        /** 空闲（没有准备，也没有在播）。 */
        IDLE,

        /** 正在后台取快照。 */
        PREPARING,

        /** 快照好了，等着开播。 */
        READY,

        /** 正在播。 */
        PLAYING,

        /** 失败了（没录到声音之类）。 */
        FAILED,
    }

    private val lock = Any()

    private var state = State.IDLE

    /** 当前代号。每次 [begin] / [cancel] 都会变，用来作废在途的回调。 */
    private var token = 0L

    /** 失败的原因（UI 要拿它提示用户）。 */
    private var failure: String? = null

    /** 当前状态。 */
    val currentState: State get() = synchronized(lock) { state }

    /** 上一次失败的原因。 */
    val failureReason: String? get() = synchronized(lock) { failure }

    /** 是不是正在准备。 */
    val isPreparing: Boolean get() = synchronized(lock) { state == State.PREPARING }

    /**
     * 开始一次准备。
     *
     * @return 本次的代号；**0 表示拒绝**（已经有一个准备在进行）。
     */
    fun begin(): Long = synchronized(lock) {
        if (state == State.PREPARING) return 0L
        token++
        state = State.PREPARING
        failure = null
        token
    }

    /**
     * 准备完成。
     *
     * @return true = 这次准备仍然有效（可以开播）；
     *         false = 已经作废（用户中途取消了）—— **快照要丢掉**。
     */
    fun complete(ticket: Long): Boolean = synchronized(lock) {
        if (ticket == 0L || ticket != token || state != State.PREPARING) return false
        state = State.READY
        true
    }

    /**
     * 准备失败。
     *
     * @return true = 这次失败仍然有效（UI 应当提示）。
     */
    fun fail(ticket: Long, reason: String): Boolean = synchronized(lock) {
        if (ticket == 0L || ticket != token || state != State.PREPARING) return false
        state = State.FAILED
        failure = reason
        true
    }

    /**
     * 开始播放（快照已经就绪）。
     *
     * @return false = 还没准备好，不能播。
     */
    fun startPlaying(): Boolean = synchronized(lock) {
        if (state != State.READY) return false
        state = State.PLAYING
        true
    }

    /**
     * 取消（用户按了停止，或者回放已经结束）。
     *
     * 代号作废 → 在途的后台回调回来时会被丢掉。
     */
    fun cancel() {
        synchronized(lock) {
            token++
            state = State.IDLE
            failure = null
        }
    }
}

/** 回放准备的结果。 */
sealed interface ReplayPreparationResult {
    /** 快照好了。 */
    class Ready(val snapshot: ByteArray) : ReplayPreparationResult

    /** 没有可播的内容（还没录到声音）。 */
    object Empty : ReplayPreparationResult

    /** 出错了。 */
    class Failed(val message: String) : ReplayPreparationResult
}

/**
 * 在后台线程做回放准备。
 *
 * ## 为什么要单独抽出来
 *
 * 引擎没法在单元测试里造 `AudioRecord` / `AudioTrack`，
 * 但「准备工作该不该在后台、取消会不会把在途的快照丢掉」恰恰是最容易写错的地方。
 *
 * 这里把**线程部分**和**引擎部分**分开：
 * - [ReplayPreparer] 只管「在后台跑一个任务、把结果报回来」；
 * - 引擎负责提供任务（取快照）和处理结果（挂上快照、开播）。
 *
 * @param executor 跑任务的执行器（测试可以换成同线程的）。
 */
class ReplayPreparer(
    private val executor: Executor = defaultExecutor(),
) {
    private val preparing = AtomicBoolean(false)

    /** 是不是正在准备。 */
    val isPreparing: Boolean get() = preparing.get()

    /**
     * 在后台线程准备回放。
     *
     * @param work 取快照的工作。返回 null 表示「没有可播的内容」。
     * @param onDone 结果回调（在**后台线程**上）。
     * @return false = 已经有一个准备在进行（这次请求被忽略）。
     */
    fun prepare(
        work: () -> ByteArray?,
        onDone: (ReplayPreparationResult) -> Unit,
    ): Boolean {
        if (!preparing.compareAndSet(false, true)) return false
        executor.execute {
            val result = try {
                val snapshot = work()
                if (snapshot == null || snapshot.isEmpty()) {
                    ReplayPreparationResult.Empty
                } else {
                    ReplayPreparationResult.Ready(snapshot)
                }
            } catch (e: Exception) {
                ReplayPreparationResult.Failed(e.message ?: "回放准备失败")
            }
            try {
                onDone(result)
            } finally {
                preparing.set(false)
            }
        }
        return true
    }

    companion object {
        /**
         * 默认执行器：一条**单线程**的后台线程。
         *
         * 单线程是为了「同一时刻只有一个准备在进行」这条不变量
         * 在**引擎之外**也成立 —— 连点两下时第二次会直接被 [prepare] 拒绝。
         */
        fun defaultExecutor(): Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "replay-prep").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }
    }
}
