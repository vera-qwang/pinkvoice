package com.vera.pinkvoice.audio

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
