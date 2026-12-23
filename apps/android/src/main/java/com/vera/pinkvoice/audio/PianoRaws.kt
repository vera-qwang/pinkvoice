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
        "e1" to Entry(R.raw.piano_e1, 2600),
        "f1" to Entry(R.raw.piano_f1, 2600),
        "fs1" to Entry(R.raw.piano_fs1, 2600),
        "g1" to Entry(R.raw.piano_g1, 2600),
        "gs1" to Entry(R.raw.piano_gs1, 2600),
        "a1" to Entry(R.raw.piano_a1, 2600),
        "as1" to Entry(R.raw.piano_as1, 2600),
        "b1" to Entry(R.raw.piano_b1, 2600),
        "c2" to Entry(R.raw.piano_c2, 1631),
        "cs2" to Entry(R.raw.piano_cs2, 2600),
        "d2" to Entry(R.raw.piano_d2, 1910),
        "ds2" to Entry(R.raw.piano_ds2, 1941),
        "e2" to Entry(R.raw.piano_e2, 2600),
        "f2" to Entry(R.raw.piano_f2, 2081),
        "fs2" to Entry(R.raw.piano_fs2, 2290),
        "g2" to Entry(R.raw.piano_g2, 1931),
        "gs2" to Entry(R.raw.piano_gs2, 1660),
        "a2" to Entry(R.raw.piano_a2, 1560),
        "as2" to Entry(R.raw.piano_as2, 1641),
        "b2" to Entry(R.raw.piano_b2, 1220),
        "c3" to Entry(R.raw.piano_c3, 1021),
        "cs3" to Entry(R.raw.piano_cs3, 2451),
        "d3" to Entry(R.raw.piano_d3, 1431),
        "ds3" to Entry(R.raw.piano_ds3, 2000),
        "e3" to Entry(R.raw.piano_e3, 2251),
        "f3" to Entry(R.raw.piano_f3, 1341),
        "fs3" to Entry(R.raw.piano_fs3, 1640),
        "g3" to Entry(R.raw.piano_g3, 2061),
        "gs3" to Entry(R.raw.piano_gs3, 1880),
        "a3" to Entry(R.raw.piano_a3, 2020),
        "as3" to Entry(R.raw.piano_as3, 1831),
        "b3" to Entry(R.raw.piano_b3, 1460),
        "c4" to Entry(R.raw.piano_c4, 990),
        "cs4" to Entry(R.raw.piano_cs4, 1231),
        "d4" to Entry(R.raw.piano_d4, 2600),
        "ds4" to Entry(R.raw.piano_ds4, 2442),
        "e4" to Entry(R.raw.piano_e4, 1071),
        "f4" to Entry(R.raw.piano_f4, 1020),
        "fs4" to Entry(R.raw.piano_fs4, 630),
        "g4" to Entry(R.raw.piano_g4, 1140),
        "gs4" to Entry(R.raw.piano_gs4, 951),
        "a4" to Entry(R.raw.piano_a4, 841),
        "as4" to Entry(R.raw.piano_as4, 1661),
        "b4" to Entry(R.raw.piano_b4, 1190),
        "c5" to Entry(R.raw.piano_c5, 300),
        "cs5" to Entry(R.raw.piano_cs5, 960),
        "d5" to Entry(R.raw.piano_d5, 1901),
        "ds5" to Entry(R.raw.piano_ds5, 380),
        "e5" to Entry(R.raw.piano_e5, 380),
        "f5" to Entry(R.raw.piano_f5, 720),
        "fs5" to Entry(R.raw.piano_fs5, 520),
        "g5" to Entry(R.raw.piano_g5, 600),
        "gs5" to Entry(R.raw.piano_gs5, 841),
        "a5" to Entry(R.raw.piano_a5, 430),
        "as5" to Entry(R.raw.piano_as5, 450),
        "b5" to Entry(R.raw.piano_b5, 630),
        "c6" to Entry(R.raw.piano_c6, 1041),
    )

    /** 查一个键的资源；没有采样时返回 null。 */
    fun entry(key: String): Entry? = byKey[key]

    /** 查一个键的资源 id；没有采样时返回 null。 */
    fun rawId(key: String): Int? = byKey[key]?.rawId

    /** 查一个键的时长（毫秒）；没有采样时返回 null。 */
    fun durationMs(key: String): Int? = byKey[key]?.durationMs
}
