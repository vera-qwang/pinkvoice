package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile


/**
 * 单生产者单消费者的字节环形缓冲区：采集线程写入，返听线程读出。
 *
 * 关键点：写满时丢弃最旧数据而不是阻塞采集线程——采集一旦阻塞，
 * 麦克风缓冲就会溢出（丢帧 + 延迟跳变），对实时音高分析是致命的。
 *
 * ## 两个真机上踩过的坑
 *
 * 1. **指针必须按取模回绕**，不能用"恰好等于 capacity"判断。
 *    读的大小不一定是 capacity 的整数倍（缓冲区里只剩零头时），
 *    `head + n == capacity` 会漏掉 `head + n > capacity` 的情况，
 *    指针变成越界值，下一次读直接 ArrayIndexOutOfBoundsException。
 *
 * 2. **size 不能超过 capacity**。写入量要算上已占用的空间，
 *    否则读写指针就此错位，size 会一路涨过 capacity。
 *
 * 蓝牙耳机断连时这两个问题同时暴露，App 直接崩了。
 *
 * ## 为什么有锁（明明是 SPSC）
 *
 * 读写确实是单生产者单消费者，但 **`clear()` 是 UI 线程调的**
 * （回放开始/结束时清空实时缓冲，见 [VoiceEngine.toggleReplay]）。
 * 它把 head/tail/size 归零的那一刻，采集线程正在写、返听线程正在读：
 * 返听线程算出的 size 可能是负数、head 可能越界 →
 * 返听线程退出，或者播出错乱的数据。
 *
 * 锁的范围只是几次数组拷贝（每次几 KB），相对于音频数据的搬运量可以忽略。
 * 换来的是下面这两条**硬不变量**永远成立。
 *
 * ## 硬不变量
 *
 * - `size` 永远在 `[0, capacity]`
 * - `head` / `tail` 永远在 `[0, capacity]`
 */
class PcmRingBuffer(private val capacity: Int) {
    private val buf = ByteArray(capacity)
    private var head = 0
    private var tail = 0
    private var size = 0

    /**
     * 环自己的锁。
     *
     * 只保护 head/tail/size 和缓冲区本身；
     * 临界区里没有任何会回调外部的调用，不会死锁。
     *
     * 以前是 `Any()` + `kotlin.synchronized` —— 那是 JVM 专有的写法，
     * 在共享核心（commonMain）里编不过。换成跨平台的 [DspLock]，
     * 语义不变（可重入互斥锁）。
     */
    private val lock = DspLock()

    /**
     * 累计丢弃的字节数。
     *
     * @Volatile：采集线程写、采集线程读、UI 线程在 clear() 里清零，
     * 不加 volatile 的话 UI 线程读到的可能是个旧值。
     */
    @Volatile
    var droppedBytes: Long = 0L
        private set

    /**
     * 写入 [len] 字节。
     *
     * 语义：缓冲最终装的是「旧内容 + 新数据」里**最新的** [capacity] 个字节，
     * 装不下的部分从最旧的开始丢。丢的是旧数据优先——新数据更新鲜。
     *
     * @return 实际写进缓冲的字节数。
     */
    fun write(src: ByteArray, off: Int, len: Int): Int = lock.withLock {
        var srcOff = off
        var remaining = len

        // 第一步：算出要丢多少。
        //
        // 设旧内容 O（size 字节）+ 新数据 N（len 字节）= C，
        // 最终要装的是 C 的最后 capacity 个字节。
        // 需要丢弃的量 = |C| - capacity = size + len - capacity。
        val excess = size + remaining - capacity
        if (excess > 0) {
            // 先丢旧数据
            val dropOld = minOf(excess, size)
            head = (head + dropOld) % capacity
            size -= dropOld
            droppedBytes += dropOld
            // 还差的部分只能从新数据里丢（跳过开头那几）
            val skipNew = excess - dropOld
            if (skipNew > 0) {
                srcOff += skipNew
                remaining -= skipNew
                droppedBytes += skipNew
            }
        }

        // 第二步：现在 size + remaining <= capacity，直接写。
        var written = 0
        while (remaining > 0) {
            val n = minOf(remaining, capacity - tail)
            copyArray(src, srcOff, buf, tail, n)
            tail = (tail + n) % capacity
            size += n
            srcOff += n
            remaining -= n
            written += n
        }
        written
    }

    /**
     * 读出最多 [len] 字节，返回实际读出的字节数。
     */
    fun read(dst: ByteArray, off: Int, len: Int): Int = lock.withLock {
        val n = minOf(len, size)
        if (n == 0) return@withLock 0
        var copied = 0
        var src = head
        while (copied < n) {
            val chunk = minOf(n - copied, capacity - src)
            copyArray(buf, src, dst, off + copied, chunk)
            src = (src + chunk) % capacity
            copied += chunk
        }
        // 取模回绕，不能写成"恰好等于 capacity"——见类注释。
        head = (head + n) % capacity
        size -= n
        n
    }

    fun clear() = lock.withLock {
        head = 0
        tail = 0
        size = 0
        droppedBytes = 0
    }

    /**
     * 内部状态的只读快照。
     *
     * 单元测试要断言不变量（size/head/tail 的取值范围），
     * 但这些字段是 private 的 —— 不能为了测试把它们改成 public，
     * 所以开一个**只读**的快照口。
     */
    // 以前用 `@VisibleForTesting`（androidx.annotation）标注 ——
    // 那是 AndroidX 的东西，共享核心（commonMain）里没有。
    // 改成 internal：同模块的测试能看见，模块外看不见，语义一样。
    fun snapshot(): RingBufferSnapshot = lock.withLock {
        RingBufferSnapshot(size = size, head = head, tail = tail, capacity = capacity)
    }
}

/**
 * 环形缓冲的内部状态快照（只读）。
 *
 * @param size 当前缓冲里的字节数。
 * @param head 读指针。
 * @param tail 写指针。
 * @param capacity 容量。
 */
data class RingBufferSnapshot(
    val size: Int,
    val head: Int,
    val tail: Int,
    val capacity: Int,
)
