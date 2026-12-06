package com.vera.pinkvoice.audio

/**
 * 频谱列的环形缓冲。
 *
 * 引擎线程写入，UI 线程读取。
 *
 * 每列包含：
 * - 一条频谱（灰度值，0–255）
 * - **同一时刻**的 F1/F2（Hz）
 *
 * F1/F2 跟频谱放在同一列里，是为了让 UI 能**逐列对齐**地画轨迹 ——
 * 点落在谱上的那个位置，就是那一刻的共振峰。
 * 如果分开存、靠时间戳对齐，中间差了半帧就会看出错位。
 *
 * ## 为什么要同时存「原始」和「平滑」两套值
 *
 * | | 原始逐帧值 | 平滑后的值 |
 * |---|---|---|
 * | 来自 | LPC 刚算出来的 `raw.f1/f2` | 跟踪器 + 25 帧中位数 |
 * | 延迟 | 0 | ≈ 190 ms |
 * | 抖动 | 几十 Hz | 几乎不动 |
 * | 用在哪 | **频谱图上的轨迹** | **界面上的大数字读数** |
 *
 * 以前轨迹画的是**平滑值** —— 于是换音时轨迹点会落在谱的**前面**约 190 ms，
 * 也就是落在**错误的那一列 / 那一个峰**上。
 * 这直接违反这个 App 的核心卖点「点落在谱的**峰**上，说明读数可信」。
 *
 * 现在：轨迹用原始值（严格同帧），读数继续用平滑值（读数要稳，不能变）。
 */
class SpectrogramHistory(
    private val capacity: Int = 2048,
    /** 每列的频点数。 */
    val bins: Int = 116,
) {
    /**
     * 保护本类共享状态的锁。
     *
     * 以前用 `@Synchronized`（JVM 专有，在共享核心的 commonMain 里编不过），
     * 现在换成跨平台的 [DspLock] —— 语义不变：可重入互斥锁，
     * 临界区一样短（几次数组拷贝）。
     */
    private val lock = DspLock()

    /** 灰度值：每列 bins 个字节。 */
    private val gray = ByteArray(capacity * bins)

    /**
     * 每列的**原始逐帧** F1（Hz），0 表示无数据。
     *
     * 频谱图上的轨迹用的就是它 —— 和频谱列**严格同帧**。
     */
    private val f1Raw = FloatArray(capacity)

    /** 每列的**原始逐帧** F2（Hz）。 */
    private val f2Raw = FloatArray(capacity)

    /** 每列的**原始逐帧** F3（Hz），0 表示这一帧没有第三个根。 */
    private val f3Raw = FloatArray(capacity)

    /** 每列的**平滑后** F1（Hz）—— 给「当前值」指示用，和大数字读数一致。 */
    private val f1Smooth = FloatArray(capacity)

    /** 每列的**平滑后** F2（Hz）。 */
    private val f2Smooth = FloatArray(capacity)

    /** 每列的时刻（纳秒）。 */
    private val times = LongArray(capacity)

    private var head = 0
    private var size = 0

    /** 累计写入的列数（UI 用它判断有没有新列）。 */
    var totalColumns: Long = 0L
        private set

    /**
     * 写一列（只有谱和轨迹值）。
     *
     * @param timeNs 这一列的时刻
     * @param grayColumn 灰度值（长度 ≥ [bins]）
     * @param f1Hz 这一列的**原始** F1（0 表示无数据）
     * @param f2Hz 这一列的**原始** F2
     */
    fun add(timeNs: Long, grayColumn: ByteArray, f1Hz: Float, f2Hz: Float) = lock.withLock<Unit> {
        add(
            timeNs = timeNs,
            source = grayColumn,
            sourceOffset = 0,
            f1RawHz = f1Hz,
            f2RawHz = f2Hz,
            f3RawHz = 0f,
            f1SmoothHz = f1Hz,
            f2SmoothHz = f2Hz,
        )
    }

    /**
     * 写一列（完整版）。
     *
     * @param f1RawHz 这一列的**原始** F1
     * @param f2RawHz 这一列的**原始** F2
     * @param f3RawHz 这一列的**原始** F3
     * @param f1SmoothHz 这一列的**平滑后** F1
     * @param f2SmoothHz 这一列的**平滑后** F2
     */
    fun add(
        timeNs: Long,
        grayColumn: ByteArray,
        f1RawHz: Float,
        f2RawHz: Float,
        f3RawHz: Float,
        f1SmoothHz: Float,
        f2SmoothHz: Float,
    ) = lock.withLock<Unit> {
        add(
            timeNs = timeNs,
            source = grayColumn,
            sourceOffset = 0,
            f1RawHz = f1RawHz,
            f2RawHz = f2RawHz,
            f3RawHz = f3RawHz,
            f1SmoothHz = f1SmoothHz,
            f2SmoothHz = f2SmoothHz,
        )
    }

    /**
     * 写一列，频谱**直接从共享缓冲按偏移拷**（不产生中间数组）。
     *
     * ## 为什么要这个重载
     *
     * 分析器每帧都要把一列（116 字节）从共享缓冲里切出来。
     * 以前是 `blockGray.copyOfRange(k * bins, (k + 1) * bins)` ——
     * **每帧一个临时数组**，60 帧/秒就是 60 个短命对象。
     * 现在直接按偏移拷，一个对象都不新建。
     *
     * @param source 共享的灰度缓冲（多列首尾相接）
     * @param sourceOffset 这一列在 [source] 里的起始位置
     */
    fun add(
        timeNs: Long,
        source: ByteArray,
        sourceOffset: Int,
        f1RawHz: Float,
        f2RawHz: Float,
        f3RawHz: Float,
        f1SmoothHz: Float,
        f2SmoothHz: Float,
    ) = lock.withLock<Unit> {
        val off = head * bins
        val n = minOf(bins, source.size - sourceOffset)
        if (n > 0) {
            copyArray(source, sourceOffset, gray, off, n)
        }
        for (i in n until bins) gray[off + i] = 0
        f1Raw[head] = f1RawHz
        f2Raw[head] = f2RawHz
        f3Raw[head] = f3RawHz
        f1Smooth[head] = f1SmoothHz
        f2Smooth[head] = f2SmoothHz
        times[head] = timeNs
        head = if (head + 1 == capacity) 0 else head + 1
        if (size < capacity) size++
        totalColumns++
    }

    /**
     * 取出**新**的列（比 [afterColumn] 新的），按时间升序。
     *
     * @param afterColumn 上次取到的列序号
     * @param outGray 输出（长度 ≥ capacity × bins）
     * @param outF1 输出（**原始**逐帧 F1）
     * @param outF2 输出（**原始**逐帧 F2）
     * @param outTime 输出
     * @return 取到的列数；同时更新列序号（通过 [lastColumn]）
     */
    // 注意：这里**不加锁**——真正干活的那个重载自己会加。
    // 以前两边都是 @Synchronized，靠可重入锁嵌套两次；现在只在内层加一次，
    // 临界区完全一样（内层那个方法体就是全部工作），少一次加解锁。
    fun copyNew(
        afterColumn: Long,
        outGray: ByteArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outTime: LongArray,
    ): Int = copyNew(afterColumn, outGray, outF1, outF2, null, null, null, outTime)

    /**
     * 取出**新**的列，顺带取 F3 和平滑值。
     *
     * @param outF3 输出（**原始**逐帧 F3）；null 表示不要
     * @param outF1Smooth 输出（平滑后 F1）；null 表示不要
     * @param outF2Smooth 输出（平滑后 F2）；null 表示不要
     */
    fun copyNew(
        afterColumn: Long,
        outGray: ByteArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outF3: FloatArray?,
        outF1Smooth: FloatArray?,
        outF2Smooth: FloatArray?,
        outTime: LongArray,
    ): Int = lock.withLock<Int> {
        val available = totalColumns - afterColumn
        if (available <= 0L) return 0
        val n = minOf(available.toInt(), minOf(size, outF1.size))
        if (n <= 0) return 0

        // 最新的列在 head-1，往前数 n 列
        var idx = head - 1
        if (idx < 0) idx = capacity - 1
        // 从最旧的那一列开始取（升序）
        for (k in 0 until n) {
            val j = (idx - (n - 1 - k) + capacity * 2) % capacity
            val off = j * bins
            copyArray(gray, off, outGray, k * bins, bins)
            outF1[k] = f1Raw[j]
            outF2[k] = f2Raw[j]
            outF3?.set(k, f3Raw[j])
            outF1Smooth?.set(k, f1Smooth[j])
            outF2Smooth?.set(k, f2Smooth[j])
            outTime[k] = times[j]
        }
        lastColumn = totalColumns
        return n
    }

    /**
     * 取**最后** [count] 列（按时间升序），**不动** [lastColumn]。
     *
     * 界面改了显示窗口时要用它把滚动缓冲**重建**一遍 ——
     * 新窗口的缓冲是空的，不重建的话用户会看到一片黑，
     * 要等新的数据一列一列填满才恢复。
     *
     * @param count 要取的列数
     * @return 实际取到的列数
     */
    // 同上：真正干活的重载自己加锁，这里不重复加。
    fun copyLast(
        count: Int,
        outGray: ByteArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outTime: LongArray,
    ): Int = copyLast(count, outGray, outF1, outF2, null, null, null, outTime)

    /** 取**最后** [count] 列，顺带取 F3 和平滑值。 */
    fun copyLast(
        count: Int,
        outGray: ByteArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outF3: FloatArray?,
        outF1Smooth: FloatArray?,
        outF2Smooth: FloatArray?,
        outTime: LongArray,
    ): Int = lock.withLock<Int> {
        val n = minOf(count, minOf(size, outF1.size))
        if (n <= 0) return 0
        // 最新的列在 head-1，往前数 n 列
        var idx = head - 1
        if (idx < 0) idx = capacity - 1
        for (k in 0 until n) {
            val j = (idx - (n - 1 - k) + capacity * 2) % capacity
            val off = j * bins
            copyArray(gray, off, outGray, k * bins, bins)
            outF1[k] = f1Raw[j]
            outF2[k] = f2Raw[j]
            outF3?.set(k, f3Raw[j])
            outF1Smooth?.set(k, f1Smooth[j])
            outF2Smooth?.set(k, f2Smooth[j])
            outTime[k] = times[j]
        }
        return n
    }

    /** 已经取到的列序号。 */
    var lastColumn: Long = 0L
        private set

    /** 清空。 */
    fun clear() = lock.withLock<Unit> {
        head = 0
        size = 0
        totalColumns = 0L
        lastColumn = 0L
    }
}
