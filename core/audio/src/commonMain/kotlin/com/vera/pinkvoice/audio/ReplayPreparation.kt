package com.vera.pinkvoice.audio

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

    private val lock = DspLock()

    private var state = State.IDLE

    /** 当前代号。每次 [begin] / [cancel] 都会变，用来作废在途的回调。 */
    private var token = 0L

    /** 失败的原因（UI 要拿它提示用户）。 */
    private var failure: String? = null

    /** 当前状态。 */
    val currentState: State get() = lock.withLock { state }

    /** 上一次失败的原因。 */
    val failureReason: String? get() = lock.withLock { failure }

    /** 是不是正在准备。 */
    val isPreparing: Boolean get() = lock.withLock { state == State.PREPARING }

    /**
     * 开始一次准备。
     *
     * @return 本次的代号；**0 表示拒绝**（已经有一个准备在进行）。
     */
    fun begin(): Long = lock.withLock {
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
    fun complete(ticket: Long): Boolean = lock.withLock {
        if (ticket == 0L || ticket != token || state != State.PREPARING) return false
        state = State.READY
        true
    }

    /**
     * 准备失败。
     *
     * @return true = 这次失败仍然有效（UI 应当提示）。
     */
    fun fail(ticket: Long, reason: String): Boolean = lock.withLock {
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
    fun startPlaying(): Boolean = lock.withLock {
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
        lock.withLock {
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
