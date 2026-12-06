package com.vera.pinkvoice.audio

import kotlin.concurrent.Volatile

/**
 * 回放缓冲：持有当前正在播放的快照，并负责从中读数据。
 *
 * 单独抽出来是因为这段逻辑最容易出竞态：
 * - 快照什么时候挂上（必须在返听线程启动**之前**，否则扬声器模式下
 *   线程会以为"没数据可喂"直接退出，回放静默地什么都不响）
 * - 谁在读、读到哪了（只有返听线程读，所以位置不是原子的也没关系）
 *
 * @param maxBytes 单次回放的最大字节数
 */
class ReplayBuffer(private val maxBytes: Int) {

    /**
     * 一段待播放的音频。
     *
     * [pos] 只有返听线程会改，所以不需要同步。
     */
    class Clip(val data: ByteArray) {
        var pos: Int = 0
        val length: Int get() = data.size
    }

    @Volatile
    private var clip: Clip? = null

    /** 当前是否有一段在播。 */
    val active: Boolean get() = clip != null

    /** 剩余未播出的字节数。 */
    val remaining: Int get() = clip?.let { it.length - it.pos } ?: 0

    /**
     * 开始播放 [data]。
     *
     * @return 实际开始播放的字节数；数据为空时返回 0（不开始）。
     */
    fun begin(data: ByteArray): Int {
        if (data.isEmpty() || data.size > maxBytes) return 0
        clip = Clip(data)
        return data.size
    }

    /**
     * 从当前快照里读数据。
     *
     * @return 读出的字节数；**0 表示已经播完**（此时应结束回放）。
     */
    /**
     * 读一段回放数据。
     *
     * @param dst 目标缓冲
     * @param maxBytes 最多读多少字节（默认读满 [dst]）
     *
     * ## 为什么要有上限
     *
     * 回放是**按采集的节奏**喂给播放器的：每来一块采集数据（48 kHz 下
     * 2048 帧 ≈ 43 ms），就读同样多的回放数据播出去。
     *
     * 如果每次都「有多少读多少」，读的速度会远快于播放速度 ——
     * 回放听起来就是**快进**，而且很快就会把缓冲读完。
     */
    fun read(dst: ByteArray, maxBytes: Int = dst.size): Int {
        val c = clip ?: return 0
        if (c.pos >= c.length) return 0
        val n = minOf(dst.size, maxBytes, c.length - c.pos)
        copyArray(c.data, c.pos, dst, 0, n)
        c.pos += n
        return n
    }

    /** 结束回放，丢掉快照。 */
    fun finish() {
        clip = null
    }
}
