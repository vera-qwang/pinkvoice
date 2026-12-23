package com.vera.pinkvoice.audio

import com.vera.pinkvoice.R

/**
 * 钢琴采样的资源表 —— **自动生成，不要手改**。
 *
 * 由 `tools/build_piano_assets.py` 生成。
 * 重新生成音频资源时顺手重跑那个脚本，本文件会一起被覆盖。
 *
 * ## 为什么要有这张表
 *
 * 资源名（`piano_c4`）和键名（`c4`）对不上是常态，
 * 而 `R.raw.piano_c4` 是**编译期**的常量 ——
 * 少一个资源，编译就报错，不会等到运行时才发现「点了没声音」。
 *
 * （运行时用 `getIdentifier` 按名字找也行，但 R8 资源压缩会把它删掉。）
 */
internal object PianoRaws {

    /** 一个键的资源：资源 id + 采样时长（毫秒）。 */
    data class Entry(val rawId: Int, val durationMs: Int)

    /** 键名 → 资源。键名的规则见共享核心的 `PianoNotes.assetKey`。 */
    private val byKey: Map<String, Entry> = mapOf(
        "e1" to Entry(R.raw.piano_e1, 4100),
        "f1" to Entry(R.raw.piano_f1, 4100),
        "g1" to Entry(R.raw.piano_g1, 4100),
        "a1" to Entry(R.raw.piano_a1, 4100),
        "b1" to Entry(R.raw.piano_b1, 4100),
        "c2" to Entry(R.raw.piano_c2, 4100),
        "d2" to Entry(R.raw.piano_d2, 4100),
        "e2" to Entry(R.raw.piano_e2, 4100),
        "f2" to Entry(R.raw.piano_f2, 4100),
        "g2" to Entry(R.raw.piano_g2, 4100),
        "a2" to Entry(R.raw.piano_a2, 4100),
        "b2" to Entry(R.raw.piano_b2, 4100),
        "c3" to Entry(R.raw.piano_c3, 4100),
        "d3" to Entry(R.raw.piano_d3, 4100),
        "e3" to Entry(R.raw.piano_e3, 4100),
        "f3" to Entry(R.raw.piano_f3, 4100),
        "g3" to Entry(R.raw.piano_g3, 4100),
        "a3" to Entry(R.raw.piano_a3, 4100),
        "b3" to Entry(R.raw.piano_b3, 4100),
        "c4" to Entry(R.raw.piano_c4, 4100),
        "d4" to Entry(R.raw.piano_d4, 4100),
        "e4" to Entry(R.raw.piano_e4, 4100),
        "f4" to Entry(R.raw.piano_f4, 4100),
        "g4" to Entry(R.raw.piano_g4, 4100),
        "a4" to Entry(R.raw.piano_a4, 4100),
        "b4" to Entry(R.raw.piano_b4, 4100),
        "c5" to Entry(R.raw.piano_c5, 3151),
        "d5" to Entry(R.raw.piano_d5, 4100),
        "e5" to Entry(R.raw.piano_e5, 4100),
        "f5" to Entry(R.raw.piano_f5, 4100),
        "g5" to Entry(R.raw.piano_g5, 4100),
        "a5" to Entry(R.raw.piano_a5, 4100),
        "b5" to Entry(R.raw.piano_b5, 4100),
        "c6" to Entry(R.raw.piano_c6, 4100),
    )

    /** 查一个键的资源；没有采样时返回 null。 */
    fun entry(key: String): Entry? = byKey[key]

    /** 查一个键的资源 id；没有采样时返回 null。 */
    fun rawId(key: String): Int? = byKey[key]?.rawId

    /** 查一个键的时长（毫秒）；没有采样时返回 null。 */
    fun durationMs(key: String): Int? = byKey[key]?.durationMs
}
