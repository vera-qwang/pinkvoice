package com.vera.pinkvoice.audio

/**
 * 钢琴参考音：**音域**、**资源命名**、以及「这个音有没有采样」。
 *
 * ## 这份表为什么在共享核心里
 *
 * 两端各自有一份「资源文件名」的约定：
 *
 * - Android：`res/raw/piano_c4.ogg`（`R.raw.piano_c4`）
 * - iOS：Bundle 里的 `piano_c4.m4a`
 *
 * 两边必须**完全一致** —— 键名对不上，iOS 上就会「点了没声音」。
 * 所以键名的生成规则放在这里，两端都从这里取。
 *
 * 资源本身由 `tools/build_piano_assets.py` 生成
 * （音源是 CC0 的 Meta Piano 采样包）。
 *
 * ## 为什么是 E1–C6
 *
 * 按「**频率轴能显示的范围**」定，不是按「人声能唱的范围」定：
 * 轴最低能滑到 40 Hz（E1），曲线上会标出它的音名 ——
 * 标了名字却点不响，是最糟的一种不一致。
 *
 * 再往上（C#6–C8）是钢琴的高音区，弦乐和金属泛音多于基频，
 * 当参考音反而会让人误判自己的音准。
 */
object PianoNotes {

    /** 最低的键：E1（MIDI 28）。 */
    const val MIN_MIDI = 28

    /** 最高的键：C6（MIDI 84）。 */
    const val MAX_MIDI = 84

    /**
     * 自然音的半音偏移（C D E F G A B）。
     *
     * 曲线上**只给自然音标音名**（C3、D3、E3…），
     * 升号那些半音只有一条淡淡的网格线、没有标签。
     *
     * 所以「能点的音」就是自然音 —— 采样也只打这些（29 个键）。
     */
    private val naturalPitchClasses = intArrayOf(0, 2, 4, 5, 7, 9, 11)

    /**
     * 键名（资源文件名里 `piano_` 后面那部分）。
     *
     * 升号用 `s`（`cs4` 而不是 `c#4`）：
     *
     * - Android 的 `res/raw` 文件名只允许 `[a-z0-9_]` —— `#` 根本放不进去；
     * - 采样包自己的命名也是 `Cs4`（SFZ 的习惯），保持一致少一次转换。
     */
    private val keyNames = arrayOf(
        "c", "cs", "d", "ds", "e", "f", "fs", "g", "gs", "a", "as", "b",
    )

    /** 这个键有没有采样。 */
    fun isAvailable(midi: Int): Boolean =
        midi in MIN_MIDI..MAX_MIDI && midi.rem(12) in naturalPitchClasses

    /**
     * 资源文件名的键名部分。
     *
     * 61 → `cs4`。
     *
     * 超出 [MIN_MIDI]..[MAX_MIDI] 的键也照样给出名字 ——
     * 调用方要先用 [isAvailable] 判断有没有采样。
     */
    fun assetKey(midi: Int): String {
        val pitchClass = ((midi % 12) + 12) % 12
        return keyNames[pitchClass] + (midi / 12 - 1)
    }

    /** 音名（带升号）：61 → `C#4`。走共享核心的 [PitchMath]，两端显示一致。 */
    fun noteName(midi: Int): String = PitchMath.midiToName(midi)

    /** 有采样的全部键（升序）。 */
    fun availableMidi(): List<Int> =
        (MIN_MIDI..MAX_MIDI).filter { it.rem(12) in naturalPitchClasses }
}
