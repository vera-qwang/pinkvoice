package com.vera.pinkvoice.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * MTF（Male to Female，跨性别声音训练）品牌色。
 *
 * 取自跨性别旗：浅蓝 #5CCEFA + 粉 #F5A8B8 + 白。
 *
 * 分两档用：
 * · **填充色**（本组）适合大面积色块——按钮、芯片、色带背景。
 *   浅色主题下它们做背景，配深墨蓝文字，对比度 7.4–7.7:1，达 WCAG AA。
 * · **描边色**（[BrandBlueInk] / [BrandPinkInk]）用于浅色背景上的细线和小字。
 *   品牌浅色本身在白底上只有 1.8:1，做 2.6dp 的曲线描边几乎看不见，
 *   所以另备一组更深的同色系（白底 3.6–3.8:1，达 WCAG 对图形元素的 3:1 要求）。
 */
val BrandBlue = Color(0xFF5CCEFA)
val BrandBlueSoft = Color(0xFF8BDCFB)
val BrandPink = Color(0xFFF5A8B8)
val BrandPinkSoft = Color(0xFFFFC2D3)

/**
 * 160–190 Hz 中性区背景渐变（浅色主题；上端 190 Hz → 下端 160 Hz）。
 *
 * 取用户给的参考图里「天蓝 → 近白 → 浅粉」那一段，映射到 160–190 Hz：
 * 中段是很宽的柔和近白（#F2EFF4），不是一条硬白线；两端微调成
 * 相邻平色带的颜色（女声 #FCE5EA / 男声 #D8F3FE），所以没有台阶。
 * 9 个色标从参考图渐变的蓝端到粉端等距采样。
 */
val TransitionBandStopsLight = listOf(
    Color(0xFFFCE5EA),
    Color(0xFFF8E8ED),
    Color(0xFFF6E9EF),
    Color(0xFFF5ECF1),
    Color(0xFFF2EFF4),
    Color(0xFFF0F2F7),
    Color(0xFFEBF3F9),
    Color(0xFFE3F4FB),
    Color(0xFFD8F3FE),
)

/**
 * 中性区色带的渐变（深色主题；上端 190 Hz → 下端 160 Hz）。
 *
 * 深色之前用 HSL 色相插值，会在中间憋出一段明显发紫的带子。
 * 改用 **OKLab 线性插值**（感知均匀）：从深蓝到深粉经过一段很轻的
 * 蓝灰色，不再发紫、也不发脏。同样 9 个色标，不经过白色。
 */
val TransitionBandStopsDark = listOf(
    Color(0xFF43363F),
    Color(0xFF403740),
    Color(0xFF3C3741),
    Color(0xFF383842),
    Color(0xFF353844),
    Color(0xFF313945),
    Color(0xFF2C3946),
    Color(0xFF283A47),
    Color(0xFF233A48),
)

/**
 * 中性区的音名、参考线和当前音高指示（浅色主题）。
 *
 * 用比女声描边档再深一点的粉：渐变的中间色变浓之后，
 * 原来的 `trace` 粉在这条带上对比度只有 ~2.5:1，10 sp 的音名会看不清。
 * 这个粉在白底上 5.2:1、在渐变带上最低 4.3:1。仍和女声区是同一色相。
 */
val TransitionInkLight = Color(0xFFC13869)

/** 中性区的音名、参考线和当前音高指示（深色主题）。 */
val TransitionInkDark = Color(0xFFFFD0DE)

/** 品牌蓝的描边档（浅色背景上的细线/小字，白底对比度 3.61:1）。 */
val BrandBlueInk = Color(0xFF2A8FC4)

/** 品牌粉的描边档（浅色背景上的细线/小字，白底对比度 3.76:1）。 */
val BrandPinkInk = Color(0xFFDB5480)

/** 品牌浅色上的文字色（深墨蓝，对比度 7.4–7.7:1）。 */
val InkOnBrand = Color(0xFF063043)

/**
 * 主题模式。
 *
 * @param storageKey 持久化用的键（[com.vera.pinkvoice.Prefs]）。
 */
enum class ThemeMode(val storageKey: String) {
    System("system"),
    Light("light"),
    Dark("dark"),
    ;

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.storageKey == key } ?: System
    }
}

/**
 * 声学相关的语义色。深浅色主题下取值不同，所以单独抽出来，
 * 避免在 Canvas 里到处 if (isSystemInDarkTheme())。
 */
data class VoicePalette(
    val maleBand: Color,
    val femaleBand: Color,
    /**
     * 165–185 Hz 中性区的色带渐变（从上端 185 Hz 到下端 165 Hz）。
     *
     * 两端接回相邻的平色带（不产生台阶），中段加浓 ——
     * 不是一块单独颜色的带子，也不是两个独立的色带。
     * 它只是参考区，不是身份判定。
     */
    val transitionBandStops: List<Color>,
    val trace: Color,
    /**
     * 第二条轨迹线的颜色。
     *
     * 频谱图上要同时画 F1 和 F2，两条线如果同色就分不清谁是谁 ——
     * 用品牌蓝给 F2、粉给 F1。
     */
    val traceSecondary: Color,
    /**
     * 网格线颜色。
     *
     * **不透明**——强度完全由绘制时的 alpha 控制。
     * 早先这里写的是半透明色（浅色 8% 黑、深色 10% 白），绘制时又用
     * `copy(alpha = ...)` 调，结果那个 alpha 被整个替换掉：
     * 深色主题的八度线变成 100% 纯白，浅色主题变成 100% 纯黑。
     */
    val grid: Color,
    val axisLabel: Color,
    val inTune: Color,
    val nearTune: Color,
    val offTune: Color,
    val meterTrack: Color,
    val meterFill: Color,
    val needleInner: Color,
    val cardBorder: Color,
    /** 当前音高指示（虚线 + 圆点）的颜色，用描边档保证细线也看得清。 */
    val primaryInk: Color,
    /** 中性区上的音名、参考线和当前音高指示的颜色（粉色系）。 */
    val transitionInk: Color,
    /** 页面背景的渐变上色（浅色偏蓝、下色偏粉，呼应跨性别旗）。 */
    val backgroundTop: Color,
    val backgroundBottom: Color,
)

// 浅色主题下的语义色都按 WCAG 校过：
//   axisLabel 4.75:1（原 2.56:1，10sp 的刻度文字太淡）
//   inTune 3.42:1、nearTune 5.14:1、offTune 3.91:1（图形元素要求 ≥3:1）
//   trace / meterFill 用描边档品牌色（3.76:1 / 3.61:1）
private val LightPalette = VoicePalette(
    maleBand = BrandBlue.copy(alpha = 0.24f),
    femaleBand = BrandPink.copy(alpha = 0.30f),
    transitionBandStops = TransitionBandStopsLight,
    trace = BrandPinkInk,
    traceSecondary = BrandBlueInk,
    grid = Color(0xFF0F1115),
    axisLabel = Color(0x9E11161C),
    inTune = Color(0xFF0E9F5E),
    nearTune = Color(0xFFC2410C),
    offTune = Color(0xFFE5484D),
    meterTrack = Color(0xFFE9ECF3),
    meterFill = BrandBlueInk,
    needleInner = Color.White,
    cardBorder = Color(0x0F0F1115),
    primaryInk = BrandBlueInk,
    transitionInk = TransitionInkLight,
    backgroundTop = Color(0xFFF4F8FE),
    backgroundBottom = Color(0xFFFDF6F9),
)

// 深色主题下品牌浅色在深底上对比度有 11:1 以上，直接用浅色档即可。
private val DarkPalette = VoicePalette(
    maleBand = BrandBlue.copy(alpha = 0.18f),
    femaleBand = BrandPink.copy(alpha = 0.20f),
    transitionBandStops = TransitionBandStopsDark,
    trace = BrandPinkSoft,
    traceSecondary = BrandBlueSoft,
    grid = Color(0xFFFFFFFF),
    axisLabel = Color(0x8CFFFFFF),
    inTune = Color(0xFF32D583),
    nearTune = Color(0xFFFDB022),
    offTune = Color(0xFFF97066),
    meterTrack = Color(0xFF2A3040),
    meterFill = BrandBlueSoft,
    needleInner = Color(0xFF0E1014),
    cardBorder = Color(0x1AFFFFFF),
    primaryInk = BrandBlueSoft,
    transitionInk = TransitionInkDark,
    backgroundTop = Color(0xFF0D1118),
    backgroundBottom = Color(0xFF16101A),
)

val LocalVoicePalette = staticCompositionLocalOf { LightPalette }

private val LightColors = lightColorScheme(
    primary = BrandBlue,
    onPrimary = InkOnBrand,
    secondary = BrandPink,
    onSecondary = InkOnBrand,
    background = Color(0xFFF4F8FE),
    onBackground = Color(0xFF0F1115),
    surface = Color.White,
    onSurface = Color(0xFF0F1115),
    surfaceVariant = Color(0xFFEDEFF6),
    onSurfaceVariant = Color(0xFF6B7280),
    outline = Color(0xFFD9DDE7),
    outlineVariant = Color(0xFFE9ECF3),
    error = Color(0xFFE5484D),
    onError = Color.White,
)

private val DarkColors = darkColorScheme(
    primary = BrandBlueSoft,
    onPrimary = InkOnBrand,
    secondary = BrandPinkSoft,
    onSecondary = Color(0xFF4A1226),
    background = Color(0xFF0D1118),
    onBackground = Color(0xFFF2F4F8),
    surface = Color(0xFF171A21),
    onSurface = Color(0xFFF2F4F8),
    surfaceVariant = Color(0xFF222732),
    onSurfaceVariant = Color(0xFF9AA3B2),
    outline = Color(0xFF2C313C),
    outlineVariant = Color(0xFF232833),
    error = Color(0xFFF97066),
    onError = Color(0xFF2A0A0A),
)

@Composable
fun PinkVoiceTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalVoicePalette provides if (darkTheme) DarkPalette else LightPalette,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            content = content,
        )
    }
}
