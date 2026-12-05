package com.vera.pinkvoice.ui

/**
 * 频谱图的滚动缓冲（纯逻辑，不依赖 Android）。
 *
 * ## 为什么单独抽出来
 *
 * 里面有一个**曾经把 App 弄崩过**的边界情况，
 * 必须能被单元测试覆盖 —— UI 层的类带着 `Bitmap`，
 * 在 JVM 单元测试里跑不了。
 *
 * ## 崩溃是怎么来的
 *
 * 采集线程每秒产出约 62 列。UI 线程被卡住的时候
 * （切后台、切页面、GC），这些列会**攒在环形缓冲里**。
 *
 * 缓冲的容量是 512 列，屏幕只放得下 480 列。
 * UI 线程一恢复，一次就把 512 列全拉出来 ——
 * 写到第 512 − 480 = **负 32** 的列上，直接 `ArrayIndexOutOfBoundsException`。
 *
 * 实测崩了两次，两次的下标都是 −32 —— 环刚好是满的。
 *
 * 所以这里**只取最后 [visibleColumns] 列**：
 * 新的在右边，旧的被挤出去，屏幕永远只显示最近的 7.7 秒。
 */
internal class SpectrogramScroll(
    /** 屏幕能显示多少列。 */
    val visibleColumns: Int,
    /** 每列多少个频点。 */
    val bins: Int,
) {
    /** 像素缓冲（行优先）：第 r 行 = 频点 (bins−1−r)，即从高频到低频。 */
    val pixels = IntArray(visibleColumns * bins)

    /**
     * 每列的**原始逐帧** F1（Hz），0 表示没测到。
     *
     * 频谱图上的轨迹用的就是它 —— 和频谱列**严格同帧**，
     * 所以点落在哪一列的峰上，就是那一帧的峰。
     */
    val f1Track = FloatArray(visibleColumns)

    /** 每列的**原始逐帧** F2（Hz）。 */
    val f2Track = FloatArray(visibleColumns)

    /** 每列的**原始逐帧** F3（Hz），0 表示这一帧没有第三个根。 */
    val f3Track = FloatArray(visibleColumns)

    /**
     * 每列的**平滑后** F1/F2（Hz）。
     *
     * 和大数字读数同源 —— 画成一条淡线，和原始的点区分开。
     */
    val f1SmoothTrack = FloatArray(visibleColumns)
    val f2SmoothTrack = FloatArray(visibleColumns)

    /** 当前值（最新一列的**原始** F1/F2）。 */
    var currentF1 = 0f
        private set
    var currentF2 = 0f
        private set

    /** 当前值（最新一列的**平滑后** F1/F2）—— 和大数字读数一致。 */
    var currentSmoothF1 = 0f
        private set
    var currentSmoothF2 = 0f
        private set

    /**
     * 清空缓冲。
     *
     * 显示窗口变了 → 滚动缓冲重建 → 先清空再重新填。
     * 不清的话旧窗口的列会留在新缓冲里，位置全是错的。
     */
    fun reset() {
        pixels.fill(0)
        f1Track.fill(0f)
        f2Track.fill(0f)
        f3Track.fill(0f)
        f1SmoothTrack.fill(0f)
        f2SmoothTrack.fill(0f)
        currentF1 = 0f
        currentF2 = 0f
        currentSmoothF1 = 0f
        currentSmoothF2 = 0f
    }

    /**
     * 把新到的列推进缓冲。
     *
     * @param gray 每列的灰度值（展平，列优先，每列 [bins] 个字节）
     * @param f1 每列的**原始** F1
     * @param f2 每列的**原始** F2
     * @param n 列数
     * @return 实际推进的列数（超过屏幕容量的部分会被丢掉）
     */
    fun push(gray: ByteArray, f1: FloatArray, f2: FloatArray, n: Int): Int =
        push(gray, f1, f2, null, null, null, n)

    /**
     * 把新到的列推进缓冲（完整版：原始轨迹 + 平滑轨迹）。
     *
     * @param f3 每列的**原始** F3；null 表示没有
     * @param f1Smooth 每列的**平滑后** F1；null 表示没有
     * @param f2Smooth 每列的**平滑后** F2；null 表示没有
     */
    fun push(
        gray: ByteArray,
        f1: FloatArray,
        f2: FloatArray,
        f3: FloatArray?,
        f1Smooth: FloatArray?,
        f2Smooth: FloatArray?,
        n: Int,
    ): Int {
        if (n <= 0) return 0

        // 只取最后 visibleColumns 列 —— 多的那些是「攒下来的」，
        // 屏幕上本来就放不下，直接丢掉最旧的。
        val take = minOf(n, visibleColumns)
        val skip = n - take

        // 左移 take 列（每一行单独移）。
        //
        // 时间从左往右走，**最新的在右边**，
        // 所以新数据进来时老数据要往**左**挤，最老的从左边掉出去。
        val shift = minOf(take, visibleColumns - 1)
        for (r in 0 until bins) {
            System.arraycopy(
                pixels, r * visibleColumns + shift,
                pixels, r * visibleColumns,
                visibleColumns - shift,
            )
        }
        // F1/F2/F3 轨迹同样左移
        System.arraycopy(f1Track, shift, f1Track, 0, visibleColumns - shift)
        System.arraycopy(f2Track, shift, f2Track, 0, visibleColumns - shift)
        System.arraycopy(f3Track, shift, f3Track, 0, visibleColumns - shift)
        System.arraycopy(f1SmoothTrack, shift, f1SmoothTrack, 0, visibleColumns - shift)
        System.arraycopy(f2SmoothTrack, shift, f2SmoothTrack, 0, visibleColumns - shift)

        // 新列写到最右边
        for (k in 0 until take) {
            val col = visibleColumns - take + k
            val src = (skip + k) * bins
            for (b in 0 until bins) {
                val g = gray[src + b].toInt() and 0xFF
                // 纵向翻转：频点 b（b=0 是最低频）放到第 (bins−1−b) 行
                val row = bins - 1 - b
                pixels[row * visibleColumns + col] =
                    (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
            f1Track[col] = f1[skip + k]
            f2Track[col] = f2[skip + k]
            f3Track[col] = f3?.get(skip + k) ?: 0f
            f1SmoothTrack[col] = f1Smooth?.get(skip + k) ?: 0f
            f2SmoothTrack[col] = f2Smooth?.get(skip + k) ?: 0f
        }
        currentF1 = f1[n - 1]
        currentF2 = f2[n - 1]
        currentSmoothF1 = f1Smooth?.get(n - 1) ?: 0f
        currentSmoothF2 = f2Smooth?.get(n - 1) ?: 0f
        return take
    }
}
