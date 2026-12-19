package com.vera.pinkvoice.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.audio.PitchHistory
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.VoiceBands
import kotlin.math.ln
import kotlin.math.roundToInt

/** 曲线重绘间隔：20 fps。曲线是慢变量，再快也看不出差别。 */
private const val CURVE_FRAME_INTERVAL_NS = 50_000_000L

/**
 * 实时音高曲线。
 *
 * 纵轴为对数频率轴，横轴为时间；背景色带标出男声 / 女声参考音域，
 * 右侧虚线 + 圆点指示"此刻听到"的音高。
 *
 * **分两层画**：静态层（色带 / 参考线 / 坐标标签）与动态层（曲线本体）。
 * 静态层的内容一帧都不变，却要占掉每帧 5 次文字测量与 5 个图元绘制；
 * 不读 tick 之后它只在自身参数变化时才重绘。
 *
 * @param offsetMs 视觉对齐偏移：曲线整体滞后多少毫秒，用来补偿
 *   "采集 → 播放" 的延迟（蓝牙耳机实测额外 378–410 ms，已自动计入）。
 * @param active 引擎是否在运行。为 false 时停止重绘，避免空闲时白烧 CPU。
 */
@Composable
fun PitchCurve(
    history: PitchHistory,
    offsetMs: Long,
    modifier: Modifier = Modifier,
    windowMs: Long = CURVE_WINDOW_MS,
    /**
     * 频率轴的可见范围。用户可以上下滑动平移、双指缩放来调整它。
     */
    range: FrequencyRange,
    textMeasurer: TextMeasurer,
    active: Boolean = true,
    /**
     * 窗口内的平均音高（Hz），用于画一条水平参考线。
     * null 表示窗口内没有检测到音高，不画。
     */
    avgHz: Float? = null,
    /**
     * 回放时冻结曲线的时间轴终点；null = 实时滚动。
     *
     * 回放不再把播放的样本喂给分析器，所以横轴必须停住，
     * 只让下方画出的播放游标向前走。
     */
    replayFreezeEndNs: Long? = null,
    /**
     * 回放进度（0...1）。由调用方在每次重绘时读取；null = 不在回放。
     * 用 lambda 而不是 Compose state：游标跟着 `tick` 重绘，不带动整屏重组。
     */
    replayProgressProvider: (() -> Float?)? = null,
) {
    // 重绘心跳（数据本身由引擎线程写入，不走 Compose 状态）
    //
    // 只在引擎运行时跳。停止监听后曲线内容不变（引擎不清空历史），
    // 留着最后一帧即可；继续空转的话，真机实测前台空闲要吃掉 90% CPU——
    // 比真正跑分析还高。
    val tick = remember { mutableLongStateOf(0L) }
    LaunchedEffect(active) {
        if (!active) {
            tick.longValue++   // 补最后一帧，保证停机瞬间的状态被画出来
            return@LaunchedEffect
        }
        var last = 0L
        while (true) {
            withFrameNanos {
                // 限速 20 fps。本机屏幕是 120 Hz，不限速就是每秒 120 次重组；
                // 实测 30 fps → 20 fps 省约 12% CPU，曲线平滑度看不出差别。
                if (it - last >= CURVE_FRAME_INTERVAL_NS) {
                    last = it
                    tick.longValue = it
                }
            }
        }
    }

    val palette = LocalVoicePalette.current

    // 绘图区高度。手势回调里拿不到 DrawScope 的尺寸，
    // 所以在这里记一份——平移时要用它换算"拖 1 像素 = 多少频率"。
    val plotHeight = remember { mutableIntStateOf(0) }

    // 上下滑动 = 平移可见频率范围；双指捏合 = 缩放。
    //
    // 用 transformable 而不是手写 pointerInput：它已经处理好了
    // 双指、锚点（捏合时以两指中点为中心）和防抖。
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        range.zoom(zoomChange)
        // panChange 是 Offset，这里只取纵向分量（横向平移对频率轴没意义）
        range.pan(panChange.y, plotHeight.intValue.toFloat())
    }

    // 复用缓冲，避免每帧分配（remember 必须在 composable 层，不能放进 DrawScope）
    val outT = remember { LongArray(4096) }
    val outHz = remember { FloatArray(4096) }
    val outClarity = remember { FloatArray(4096) }
    val outRms = remember { FloatArray(4096) }

    Box(
        modifier
            .transformable(transformState)
            .onSizeChanged { plotHeight.intValue = it.height },
    ) {
        // ---- 静态层：音域色带 / 半音辅助线 / 音名 + 频率 ----
        // 不读 tick，因此只在自身参数变化时才重绘。
        // 再用 graphicsLayer 把它提升成独立硬件层：内容不变时合成器直接复用
        // 上一帧的纹理，不必每帧重新上传。
        Canvas(
            Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
        ) {
            // 范围在**绘制时**读取（而不是作为参数传进来）：
            // 这样滑动只触发重绘，不会引起重组。
            val fMin = range.min
            val fMax = range.max
            val plotLeft = LEFT_AXIS_DP.toPx()
            val plotRight = (size.width - RIGHT_AXIS_DP.toPx()).coerceAtLeast(plotLeft + 1f)
            val plotWidth = plotRight - plotLeft
            // 绘图区高度扣掉底部的音名标签位置
            val plotH = (size.height - BOTTOM_LABEL_DP.toPx()).coerceAtLeast(1f)
            drawBands(textMeasurer, plotLeft, plotWidth, plotH, fMin, fMax, palette)

            // 半音网格：每半音一条淡线，看得出当前唱在哪个音级。
            //
            // 强度只有两档：八度线明显一点，半音线更淡。
            //
            // 早先还分"在音域色带里 / 不在"两档，现在去掉了——色带改成
            // **整片铺满**之后（分界线以下全是男声区，以上全是女声区），
            // 整个绘图区都在色带上，没有"带外"这个概念了。而且那两档
            // 的差距太大（八度线 1.0 vs 0.55，半音线 0.45 vs 0.18），
            // 一滑到色带边界外，整片网格线会突然变亮，看着像有一道白线。
            //
            // 另外注意 palette.grid 现在是**不透明**色：这里用
            // copy(alpha = ...) 调强度才准。早先它自带 8%/10% 的 alpha，
            // 被 copy(alpha = 1f) 整个替换掉，八度线就成了 100% 纯黑/纯白。
            for (midi in midiRange(fMin, fMax)) {
                val hz = PitchMath.midiToHz(midi).toFloat()
                val y = yFor(hz, plotH, fMin, fMax)
                val isOctave = midi % 12 == 0
                drawLine(
                    color = palette.grid.copy(alpha = if (isOctave) 0.55f else 0.18f),
                    start = Offset(plotLeft, y),
                    end = Offset(plotRight, y),
                    strokeWidth = if (isOctave) 1.4f else 1f,
                )
            }

            // 全音标注：**音名在曲线区左边，频率在曲线区右边**。
            //
            // 之前两者都挤在左侧一栏里：要么中间留大片空白，
            // 要么挤成一团。现在左右分栏——左边一列音名贴着左边缘，
            // 右边一列频率贴着右边缘，曲线区在中间。
            // 两个数各自有稳定的对齐边，读起来是一行行"音名 → 频率"。
            //
            // 标签按所在音域着色：女声区粉色、男声区蓝色、其余中性灰。
            for (midi in midiRange(fMin, fMax)) {
                if (!isWholeTone(midi)) continue
                val hz = PitchMath.midiToHz(midi)
                val y = yFor(hz.toFloat(), plotH, fMin, fMax)
                val color = bandColorOf(hz.toFloat(), palette)
                val isOctave = midi % 12 == 0

                drawLabel(
                    textMeasurer = textMeasurer,
                    text = PitchMath.midiToName(midi),
                    x = 0f,
                    y = y - 7f,
                    style = TextStyle(
                        fontSize = 10.sp,
                        color = color,
                        fontWeight = if (isOctave) FontWeight.Bold else FontWeight.Normal,
                    ),
                )
                // 频率右对齐到画布右边缘
                val hzText = hz.roundToInt().toString()
                val hzSize = textMeasurer.measure(
                    hzText,
                    TextStyle(fontSize = 9.sp, color = palette.axisLabel),
                ).size
                drawLabel(
                    textMeasurer = textMeasurer,
                    text = hzText,
                    x = size.width - hzSize.width,
                    y = y - 6.5f,
                    style = TextStyle(fontSize = 9.sp, color = palette.axisLabel),
                )
            }
        }

        // ---- 动态层：曲线本体 + 当前音高指示 ----
        Canvas(Modifier.fillMaxSize()) {
            // 依赖 tick，保证每帧重绘
            @Suppress("UNUSED_EXPRESSION")
            tick.longValue

            val fMin = range.min
            val fMax = range.max
            val w = size.width
            val h = size.height
            // 和静态层一样，底部留出音名标签的位置
            val plotH = (h - BOTTOM_LABEL_DP.toPx()).coerceAtLeast(1f)
            val plotLeft = LEFT_AXIS_DP.toPx()
            val plotRight = (w - RIGHT_AXIS_DP.toPx()).coerceAtLeast(plotLeft + 1f)
            val plotWidth = plotRight - plotLeft

            val replayProgress = replayProgressProvider?.invoke()
            val endNs = replayFreezeEndNs
                ?: (history.latestTimeNs - offsetMs * 1_000_000L)
            val startNs = endNs - windowMs * 1_000_000L

            val n = history.copyRange(startNs, endNs, outT, outHz, outClarity, outRms)
            if (n > 0) {
                val path = Path()
                var started = false
                var lastT = 0L
                for (i in 0 until n) {
                    val t = outT[i]
                    val hz = outHz[i]
                    val cl = outClarity[i]
                    val x = plotLeft + plotWidth *
                        ((t - startNs).toFloat() / (windowMs * 1_000_000f)).coerceIn(0f, 1f)
                    if (hz <= 0f || cl < 0.3f) {
                        started = false
                        continue
                    }
                    val y = yFor(hz, plotH, fMin, fMax)
                    // 时间上出现大跳变说明中间断了（清音/无声），断开曲线
                    if (started && t - lastT > 120_000_000L) started = false
                    if (!started) {
                        path.moveTo(x, y)
                        started = true
                    } else {
                        path.lineTo(x, y)
                    }
                    lastT = t
                }
                // 底下垫一层宽而淡的描边，做出发光感
                drawPath(
                    path = path,
                    color = palette.trace.copy(alpha = 0.18f),
                    style = Stroke(width = 9.dp.toPx()),
                )
                drawPath(
                    path = path,
                    color = palette.trace,
                    style = Stroke(width = 2.6.dp.toPx()),
                )
            }

            // 时间轴标注画在卡片底部的信息条里（不在这里）——
            // 绘图区下面已经留了位置，标在这里会把曲线压住。

            // 窗口平均音高参考线：练声时能一眼看出"我整体在多高"
            //
            // 颜色跟着它所在的音域走：平均音高落在女声区就是粉色，
            // 落在男声区就是蓝色。这样虚线和背景色带、左侧音名、
            // 右上角的大音名是同一套语义，不用再解释"这个蓝是什么意思"。
            if (avgHz != null && avgHz > 0f) {
                val y = yFor(avgHz, plotH, fMin, fMax)
                drawLine(
                    color = bandColorOf(avgHz, palette).copy(alpha = 0.55f),
                    start = Offset(plotLeft, y),
                    end = Offset(plotRight, y),
                    strokeWidth = 1.2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(10f, 6f),
                        phase = 0f,
                    ),
                )
            }

            if (replayProgress != null) {
                // 回放游标：在冻结的曲线上画一根竖线，按已播放进度从左往右走。
                val cursorX = plotLeft + plotWidth * replayProgress.coerceIn(0f, 1f)
                drawLine(
                    color = palette.grid.copy(alpha = 0.8f),
                    start = Offset(cursorX, 0f),
                    end = Offset(cursorX, plotH),
                    strokeWidth = 1.5.dp.toPx(),
                )
            } else {
                // 右侧当前音高指示（取"此刻听到"的那一点）
                //
                // 用**实线** + 圆点，和平均音高的虚线区分开——
                // 两条都是虚线的时候很容易看混，图例只解释了一条。
                // 颜色跟着当前音高所在的音域走。
                val heard = history.sampleAt(endNs)
                if (heard != null && heard.hz > 0f && heard.clarity >= 0.3f) {
                    val y = yFor(heard.hz, plotH, fMin, fMax)
                    val ink = bandColorOf(heard.hz, palette)
                    drawLine(
                        color = ink,
                        start = Offset(plotLeft, y),
                        end = Offset(plotRight, y),
                        strokeWidth = 1.4.dp.toPx(),
                    )
                    drawCircle(
                        ink,
                        radius = 5.dp.toPx(),
                        center = Offset(plotRight - 6.dp.toPx(), y),
                    )
                }
            }
        }
    }
}

/**
 * 音域标签的纵向位置（文字顶边）。
 *
 * 色带是无限延伸的，所以标签有两种摆法：
 * - 视野横跨分界线 → 贴着分界线（女声在上、男声在下）
 * - 整个视野都在同一侧 → 贴在绘图区的上/下边缘
 *
 * @param female 要算女声标签（true）还是男声标签（false）
 * @param splitY 分界线（164.81 Hz / E3）的 y 坐标
 * @param labelHeight 文字高度（px）
 * @param gap 与分界线/边缘的间距（px）
 * @return 标签顶边的 y；该音域完全不在视野内时返回 null（不画）
 */
internal fun bandLabelY(
    female: Boolean,
    fMin: Float,
    fMax: Float,
    splitY: Float,
    height: Float,
    labelHeight: Float,
    gap: Float,
): Float? {
    // 分界线按 **Float** 比较。
    //
    // fMin / fMax 都是 Float，而共享核心那个 Double 的 164.81
    // 转成 Float 是 164.8099975 —— 拿 Double 去比，
    // 「范围下界刚好等于分界线」就会被判成「跨过分界线」，
    // 于是男声标签被放到画布底下（越界，画不出来）。
    // 两边都用同一个 Float 才自洽。
    val boundary = BandBoundaryHz.toFloat()
    val y = if (female) {
        // 女声区在分界以上
        if (fMax <= boundary) {
            null
        } else if (fMin >= boundary) {
            // 整个视野都在女声区 → 贴顶部
            gap
        } else {
            splitY - gap - labelHeight
        }
    } else {
        // 男声区在分界以下
        if (fMin >= boundary) {
            null
        } else if (fMax <= boundary) {
            // 整个视野都在男声区 → 贴底部
            height - gap - labelHeight
        } else {
            splitY + gap
        }
    }
    // 兜底：标签**一定**在画布内。
    //
    // 上面几个分支算出来的位置都落在画布内，但只要分界线被钳到边缘
    // （比如范围下界刚好贴着分界线），就可能差那么几个像素。
    // 越界的标签画不出来 —— 早先还因为负的布局约束直接崩过。
    return y?.coerceIn(0f, (height - labelHeight).coerceAtLeast(0f))
}

private fun DrawScope.drawBands(
    textMeasurer: TextMeasurer,
    left: Float,
    width: Float,
    height: Float,
    fMin: Float,
    fMax: Float,
    palette: VoicePalette,
) {
    // 男女声分界（E3 = 164.81 Hz）
    val splitY = yFor(BandBoundaryHz.toFloat(), height, fMin, fMax)

    // 色带是**无限延伸**的：分界以下整片男声区浅蓝，以上整片女声区浅粉。
    //
    // 之前色带是有限区间（82–147 / 147–255），滑到 255 Hz 以上时
    // 两个色带都在视野外，整个绘图区变成一片空白——看着像坏了。
    // 现在色带只回答"这里是男声还是女声"，边界只有一条：
    // BandBoundaryHz = 164.81 Hz（E3）。
    drawRect(
        color = palette.femaleBand,
        topLeft = Offset(left, 0f),
        size = Size(width, splitY),
    )
    drawRect(
        color = palette.maleBand,
        topLeft = Offset(left, splitY),
        size = Size(width, height - splitY),
    )
    // 标签只在对应音域**可见**时画。
    //
    // 位置由 bandLabelY 算——它保证标签一定在画布内。
    // （之前是无条件画、位置取自 yFor(音域边界)，而 yFor 会把频率钳到
    //   可见范围，范围滑到音域外时标签会被放到画布**下方**，
    //   drawText 算出负的布局约束，直接把 App 干翻。）
    val labelHeight = 11f.dp.toPx()
    val gap = 4f.dp.toPx()
    bandLabelY(true, fMin, fMax, splitY, height, labelHeight, gap)?.let { labelY ->
        drawLabel(
            textMeasurer = textMeasurer,
            text = "女声",
            x = left + 8.dp.toPx(),
            y = labelY,
            style = TextStyle(
                fontSize = 10.sp,
                color = palette.trace.copy(alpha = 0.9f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
    bandLabelY(false, fMin, fMax, splitY, height, labelHeight, gap)?.let { labelY ->
        drawLabel(
            textMeasurer = textMeasurer,
            text = "男声",
            x = left + 8.dp.toPx(),
            y = labelY,
            style = TextStyle(
                fontSize = 10.sp,
                color = palette.primaryInk.copy(alpha = 0.9f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

/**
 * 画一段文字，位置自动夹在画布内。
 *
 * drawText 会用「画布尺寸 − 文字位置」当布局约束，位置越界就会算出
 * 负的 maxWidth/maxHeight，Compose 直接抛异常。夹一下就不会。
 */
private fun DrawScope.drawLabel(
    textMeasurer: TextMeasurer,
    text: String,
    x: Float,
    y: Float,
    style: TextStyle,
) {
    val safeX = x.coerceIn(0f, (size.width - 1f).coerceAtLeast(0f))
    val safeY = y.coerceIn(0f, (size.height - 1f).coerceAtLeast(0f))
    drawText(
        textMeasurer = textMeasurer,
        text = text,
        topLeft = Offset(safeX, safeY),
        style = style,
    )
}

/**
 * 坐标栏宽度：音名在曲线区左边，频率在曲线区右边。
 *
 * 左栏只放音名（"C4" 两个字符，10 sp 约 18 dp），
 * 右栏只放频率（三位数，9 sp 约 20 dp）。
 */
private val LEFT_AXIS_DP = 22.dp

/**
 * 绘图区底部给音名标签留的位置（dp）。
 *
 * 最低音的标签画在 `y - 7px`，10 sp 的文字会往下探出绘图区约 6 px。
 * 不留这一条的话，最下面那个音名会被画布裁掉半截。
 *
 * 8 dp 够用（10 sp 的标签墨迹下沿大约探出 6 dp）；12 dp 会在底部
 * 多出一截没内容的留白（真机反馈「下边留白太大」，和 iOS 同步收紧）。
 */
private val BOTTOM_LABEL_DP = 8.dp
private val RIGHT_AXIS_DP = 26.dp

/** 自然音的半音偏移（C D E F G A B）。 */
private val NATURAL_PITCH_CLASSES = intArrayOf(0, 2, 4, 5, 7, 9, 11)

private fun isWholeTone(midi: Int): Boolean = midi % 12 in NATURAL_PITCH_CLASSES

/** 落在 [fMin, fMax] 内的所有半音的 MIDI 号。 */
private fun midiRange(fMin: Float, fMax: Float): IntRange {
    val lo = kotlin.math.ceil(PitchMath.hzToMidi(fMin.toDouble())).toInt()
    val hi = kotlin.math.floor(PitchMath.hzToMidi(fMax.toDouble())).toInt()
    return lo..hi
}

/**
 * 某个频率所在音域的标签色。
 *
 * **只按分界线判**：分界线以上是女声区（粉色），以下是男声区（蓝色）。
 *
 * 早先还有个"中性灰"的档 —— 只有 82–255 Hz 之间才算有音域。
 * 但**画出来的色带不是这么画的**：分界线以下整片男声区浅蓝、
 * 以上整片女声区浅粉，一直铺到画布边缘。
 * 于是 C4（261.6 Hz）往上的音名全是灰色的，**画在粉色带上** ——
 * 用户反馈"B3 以上的音阶不是粉色而是灰色"。
 *
 * 现在和色带、和共享核心的 [VoiceBands.isFemaleBand] 完全一致：
 * 三处都是同一条分界线，没有"灰色"这一档。
 *
 * 坐标轴刻度和读数卡的大音名共用这个判定，两处颜色永远一致。
 */
internal fun bandColorOf(hz: Float, palette: VoicePalette): Color =
    if (VoiceBands.isFemaleBand(hz.toDouble())) palette.trace else palette.primaryInk

/** 对数频率轴：频率越高越靠上。 */
internal fun yFor(hz: Float, height: Float, fMin: Float, fMax: Float): Float {
    val l = ln(hz.coerceIn(fMin, fMax).toDouble())
    val t = ((l - ln(fMin.toDouble())) / (ln(fMax.toDouble()) - ln(fMin.toDouble()))).toFloat()
    return height - t * height
}
