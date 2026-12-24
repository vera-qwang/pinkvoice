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
        "e1" to Entry(R.raw.piano_e1, 700),
        "f1" to Entry(R.raw.piano_f1, 700),
        "fs1" to Entry(R.raw.piano_fs1, 700),
        "g1" to Entry(R.raw.piano_g1, 700),
        "gs1" to Entry(R.raw.piano_gs1, 700),
        "a1" to Entry(R.raw.piano_a1, 700),
        "as1" to Entry(R.raw.piano_as1, 700),
        "b1" to Entry(R.raw.piano_b1, 700),
        "c2" to Entry(R.raw.piano_c2, 700),
        "cs2" to Entry(R.raw.piano_cs2, 700),
        "d2" to Entry(R.raw.piano_d2, 700),
        "ds2" to Entry(R.raw.piano_ds2, 700),
        "e2" to Entry(R.raw.piano_e2, 700),
        "f2" to Entry(R.raw.piano_f2, 700),
        "fs2" to Entry(R.raw.piano_fs2, 700),
        "g2" to Entry(R.raw.piano_g2, 700),
        "gs2" to Entry(R.raw.piano_gs2, 700),
        "a2" to Entry(R.raw.piano_a2, 700),
        "as2" to Entry(R.raw.piano_as2, 700),
        "b2" to Entry(R.raw.piano_b2, 700),
        "c3" to Entry(R.raw.piano_c3, 700),
        "cs3" to Entry(R.raw.piano_cs3, 700),
        "d3" to Entry(R.raw.piano_d3, 700),
        "ds3" to Entry(R.raw.piano_ds3, 700),
        "e3" to Entry(R.raw.piano_e3, 700),
        "f3" to Entry(R.raw.piano_f3, 700),
        "fs3" to Entry(R.raw.piano_fs3, 700),
        "g3" to Entry(R.raw.piano_g3, 700),
        "gs3" to Entry(R.raw.piano_gs3, 700),
        "a3" to Entry(R.raw.piano_a3, 700),
        "as3" to Entry(R.raw.piano_as3, 700),
        "b3" to Entry(R.raw.piano_b3, 700),
        "c4" to Entry(R.raw.piano_c4, 700),
        "cs4" to Entry(R.raw.piano_cs4, 700),
        "d4" to Entry(R.raw.piano_d4, 700),
        "ds4" to Entry(R.raw.piano_ds4, 700),
        "e4" to Entry(R.raw.piano_e4, 700),
        "f4" to Entry(R.raw.piano_f4, 700),
        "fs4" to Entry(R.raw.piano_fs4, 570),
        "g4" to Entry(R.raw.piano_g4, 700),
        "gs4" to Entry(R.raw.piano_gs4, 700),
        "a4" to Entry(R.raw.piano_a4, 700),
        "as4" to Entry(R.raw.piano_as4, 700),
        "b4" to Entry(R.raw.piano_b4, 700),
        "c5" to Entry(R.raw.piano_c5, 270),
        "cs5" to Entry(R.raw.piano_cs5, 700),
        "d5" to Entry(R.raw.piano_d5, 560),
        "ds5" to Entry(R.raw.piano_ds5, 350),
        "e5" to Entry(R.raw.piano_e5, 340),
        "f5" to Entry(R.raw.piano_f5, 580),
        "fs5" to Entry(R.raw.piano_fs5, 470),
        "g5" to Entry(R.raw.piano_g5, 540),
        "gs5" to Entry(R.raw.piano_gs5, 370),
        "a5" to Entry(R.raw.piano_a5, 340),
        "as5" to Entry(R.raw.piano_as5, 400),
        "b5" to Entry(R.raw.piano_b5, 580),
        "c6" to Entry(R.raw.piano_c6, 700),
    )

    /** 查一个键的资源；没有采样时返回 null。 */
    fun entry(key: String): Entry? = byKey[key]

    /** 查一个键的资源 id；没有采样时返回 null。 */
    fun rawId(key: String): Int? = byKey[key]?.rawId

    /** 查一个键的时长（毫秒）；没有采样时返回 null。 */
    fun durationMs(key: String): Int? = byKey[key]?.durationMs
}
