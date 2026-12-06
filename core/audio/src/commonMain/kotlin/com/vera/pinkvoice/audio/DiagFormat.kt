package com.vera.pinkvoice.audio

import kotlin.math.ceil
import kotlin.math.floor

/**
 * 诊断日志里的数字格式化。
 *
 * ## 为什么不用 `String.format`
 *
 * `String.format` 在 Kotlin 里是 `kotlin.text.format`，而它**只存在于 JVM**
 * （kotlin-stdlib 的 `StringsJVM.kt`）—— commonMain 里没有。
 *
 * 更麻烦的是它**受 locale 影响**：`"%.1f".format(1.23)` 在德语 locale 下
 * 打印 `1,23`（逗号是小数点）。诊断日志是要拿去跟别人对数字的，
 * 逗号小数点会让对账的人以为程序算错了。
 *
 * 所以这里手写一份：**固定用 '.' 作小数点**，不跟 locale 走。
 *
 * ## 取整语义对齐 Java 的 `%.Nf`
 *
 * Java 的 `Formatter` 用 `RoundingMode.HALF_UP`（四舍五入，负数远离零）。
 * 注意这和 `kotlin.math.roundToInt` **不一样**：
 * 后者是「向 +∞ 取整」（`-0.5.roundToInt()` 得到 0），负半数时两者结果不同。
 *
 * 频率都是正数，理论上撞不上；但这份代码是给「对数字」用的，
 * 语义还是对齐 Java 比较好 —— 免得以后有人拿 Java 的输出做基线对不上。
 */
fun formatHz(v: Float): String = formatFixed(v.toDouble(), decimals = 0)

/** 按 Java `%.Nf` 的语义格式化（固定小数点，不跟 locale 走）。 */
fun formatFixed(v: Double, decimals: Int): String {
    require(decimals >= 0) { "decimals 必须 >= 0" }
    var scale = 1L
    repeat(decimals) { scale *= 10 }
    // Java 的做法：先按 scale 放大，再对放大后的值按 HALF_UP 取整。
    val scaled = roundHalfUp(v * scale)
    val neg = scaled < 0
    val abs = if (neg) -scaled else scaled
    val whole = abs / scale
    if (decimals == 0) {
        return (if (neg) "-" else "") + whole
    }
    val frac = abs % scale
    // 补零到 decimals 位：3 -> "03"
    val fracText = frac.toString().padStart(decimals, '0')
    return (if (neg) "-" else "") + whole + "." + fracText
}

/**
 * 四舍五入（HALF_UP，负数远离零）。
 *
 * 入参是**已经放大过**的值（见 [formatFixed]），返回取整后的整数。
 */
private fun roundHalfUp(scaled: Double): Long {
    val rounded = if (scaled >= 0) floor(scaled + 0.5) else ceil(scaled - 0.5)
    return rounded.toLong()
}
