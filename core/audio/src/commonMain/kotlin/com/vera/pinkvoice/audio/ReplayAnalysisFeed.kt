package com.vera.pinkvoice.audio

/**
 * 回放音频的「分析馈送」通道。
 *
 * ## 为什么需要它
 *
 * 回放时，频谱图和曲线要显示的应该是**正在播放的内容**，
 * 而不是麦克风此刻收到的东西。
 *
 * 而播放线程（[VoiceEngine] 的 monitorLoop）和分析线程（captureLoop）
 * 是两个线程：
 *
 * - 播放线程从 [ReplayBuffer] 读数据、喂给 AudioTrack
 * - 分析线程要拿到**同一段**数据去分析
 *
 * 这个通道就是两者之间的交接带：播放线程写，分析线程读。
 *
 * ## 为什么不是「分析线程自己去读 ReplayBuffer」
 *
 * 那样两个线程会抢同一个缓冲 —— 谁先读到、读到哪一段都不确定，
 * 分析的内容和听到的内容就对不上了。
 *
 * ## 满了怎么办
 *
 * 丢**最老**的数据。
 *
 * 分析慢于播放时（机器忙、分析线程被调度延迟），
 * 馈送里会积压。积压得越久，显示落后于声音越多 ——
 * 丢最老的正好把落后的量减到最小，总比无限增长好。
 */
class ReplayAnalysisFeed(
    /** 容量（字节）。 */
    capacityBytes: Int,
) {
    /**
     * 保护本类共享状态的锁。
     *
     * 以前用 `@Synchronized`（JVM 专有，在共享核心的 commonMain 里编不过），
     * 现在换成跨平台的 [DspLock] —— 语义不变：可重入互斥锁，
     * 临界区一样短（几次数组拷贝）。
     */
    private val lock = DspLock()

    private val buf = ByteArray(capacityBytes.coerceAtLeast(1024))

    /** 写指针。 */
    private var head = 0

    /** 可读字节数。 */
    private var count = 0

    /** 累计写入的字节数（诊断用）。 */
    var totalWritten: Long = 0L
        private set

    /** 累计因为溢出而丢弃的字节数（诊断用）。 */
    var totalDropped: Long = 0L
        private set

    /** 写入 [len] 个字节。 */
    fun write(src: ByteArray, len: Int) = lock.withLock<Unit> {
        if (len <= 0) return

        // 一次写得比缓冲还大时，**只保留最新的那些** ——
        // 丢最老的原则在这里也适用（老的已经被更新的取代了）。
        var srcOff = 0
        var remaining = len
        if (remaining > buf.size) {
            srcOff = remaining - buf.size
            remaining = buf.size
            totalDropped += (len - buf.size).toLong()
        }

        var written = 0
        while (written < remaining) {
            val space = buf.size - count
            if (space == 0) {
                // 满了：丢掉最老的一段，腾出位置。
                // 逐字节丢太慢，一次挪一整段。
                dropOldest()
                continue
            }
            val chunk = minOf(space, remaining - written)
            val first = minOf(chunk, buf.size - head)
            copyArray(src, srcOff + written, buf, head, first)
            if (chunk > first) {
                copyArray(src, srcOff + written + first, buf, 0, chunk - first)
            }
            head = (head + chunk) % buf.size
            count += chunk
            written += chunk
        }
        totalWritten += remaining
    }

    /**
     * 读出最多 [maxBytes] 个字节。
     *
     * @return 实际读到的字节数（0 表示暂时没有数据）。
     */
    fun read(dst: ByteArray, maxBytes: Int = dst.size): Int = lock.withLock<Int> {
        if (count <= 0) return 0
        val n = minOf(count, maxBytes)
        val start = (head - count + buf.size) % buf.size
        val first = minOf(n, buf.size - start)
        copyArray(buf, start, dst, 0, first)
        if (n > first) {
            copyArray(buf, 0, dst, first, n - first)
        }
        count -= n
        return n
    }

    /** 丢掉最老的 [n] 个字节。 */
    private fun dropOldest() {
        val drop = minOf(count, buf.size / 8)
        count -= drop
        totalDropped += drop
        // 写指针不动 —— 读指针（head - count）自然前移。
        if (count < 0) count = 0
    }

    /** 清空。 */
    fun clear() = lock.withLock<Unit> {
        head = 0
        count = 0
    }

    /** 当前积压的字节数（诊断用）。 */
    val pending: Int get() = count
}
