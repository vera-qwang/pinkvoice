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
 * 点落在谱上的那个位置，就是那��刻的共振峰。
 * 如果分开存、靠时间戳对齐，中间差了半帧就会看出错位。
 */
class SpectrogramHistory(
    private val capacity: Int = 2048,
    /** 每列的频点数。 */
    val bins: Int = 116,
) {
    /** 灰度值：每列 bins 个字节。 */
    private val gray = ByteArray(capacity * bins)

    /** 每列的 F1（Hz），0 表示无数据。 */
    private val f1 = FloatArray(capacity)

    /** 每列的 F2（Hz）。 */
    private val f2 = FloatArray(capacity)

    /** 每列的时刻（纳秒）。 */
    private val times = LongArray(capacity)

    private var head = 0
    private var size = 0

    /** 累计写入的列数（UI 用它判断有没有新列）。 */
    var totalColumns: Long = 0L
        private set

    /**
     * 写一列。
     *
     * @param timeNs 这一列的时刻
     * @param grayColumn 灰度值（长度 ≥ [bins]）
     * @param f1Hz 这一列的 F1（0 表示无数据）
     * @param f2Hz 这一列的 F2
     */
    @Synchronized
    fun add(timeNs: Long, grayColumn: ByteArray, f1Hz: Float, f2Hz: Float) {
        val off = head * bins
        val n = minOf(bins, grayColumn.size)
        System.arraycopy(grayColumn, 0, gray, off, n)
        for (i in n until bins) gray[off + i] = 0
        f1[head] = f1Hz
        f2[head] = f2Hz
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
     * @param outF1 输出
     * @param outF2 输出
     * @param outTime 输出
     * @return 取到的列数；同时更新列序号（通过 [lastColumn]）
     */
    @Synchronized
    fun copyNew(
        afterColumn: Long,
        outGray: ByteArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outTime: LongArray,
    ): Int {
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
            System.arraycopy(gray, off, outGray, k * bins, bins)
            outF1[k] = f1[j]
            outF2[k] = f2[j]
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
    @Synchronized
    fun copyLast(
        count: Int,
        outGray: ByteArray,
        outF1: FloatArray,
        outF2: FloatArray,
        outTime: LongArray,
    ): Int {
        val n = minOf(count, minOf(size, outF1.size))
        if (n <= 0) return 0
        // 最新的列在 head-1，往前数 n 列
        var idx = head - 1
        if (idx < 0) idx = capacity - 1
        for (k in 0 until n) {
            val j = (idx - (n - 1 - k) + capacity * 2) % capacity
            val off = j * bins
            System.arraycopy(gray, off, outGray, k * bins, bins)
            outF1[k] = f1[j]
            outF2[k] = f2[j]
            outTime[k] = times[j]
        }
        return n
    }

    /** 已经取到的列序号。 */
    var lastColumn: Long = 0L
        private set

    /** 清空。 */
    @Synchronized
    fun clear() {
        head = 0
        size = 0
        totalColumns = 0L
        lastColumn = 0L
    }
}
