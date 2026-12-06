package com.vera.pinkvoice.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.SpectrogramHistory
import kotlin.math.roundToInt

/**
 * 可见的时间跨度由**显示窗口**决定，列数按 [AnalysisTiming] 算。
 *
 * 以前是写死的 480 列（≈ 7.7 秒，标成「8 秒前」），
 * 现在跟着「回放窗口」走 —— 图形上看到的，就是回放会播出来的。
 */

/** 重绘间隔：20 fps。频谱是慢变量，再快也看不出差别。 */
private const val SPECTRO_FRAME_INTERVAL_NS = 50_000_000L

/**
 * 频率轴范围（Hz，**线性**刻度）。
 *
 * ## 为什么是线性
 *
 * 位图本身是**按频点线性排的**（第 k 个频点 = k × 43 Hz），
 * 画到屏幕上如果用对数轴，谱和点就对不上了 ——
 * 点会落在谱的错误位置上，「点落在峰上」这个判断就废了。
 *
 * 参照工具的频谱图也是线性轴：
 * 拿它的截图反推，红点峰值在高度的 12% / 28% / 53% 处，
 * 换算成频率正好是 F1≈660、F2≈1540、F3≈2900 —— 线性轴成立。
 * 用对数轴反推会得出 F1≈83 Hz，不可能。
 */
private const val FREQ_MIN = 0f
private const val FREQ_MAX = 5000f

/**
 * 频谱图 + F1/F2 轨迹。
 *
 * 和专业语音工具的「频谱图上叠加共振峰」是同一种看法：
 *
 * - **背景**：滚动频谱（横轴时间，纵轴频率，**线性**刻度 0–5000 Hz）
 * - **粉点**：F1 和 F2 的轨迹，一列一个点
 *
 * ## 为什么纵轴是**线性**刻度
 *
 * 位图本身是**按频点线性排的**（第 k 个频点 = k × 43 Hz），
 * 画到屏幕上如果用对数轴，谱和点就对不上了 ——
 * 点会落在谱的错误位置上，「点落在峰上」这个判断就废了。
 *
 * 参照工具的频谱图也是线性轴：
 * 拿它的截图反推，红点峰值在高度的 12% / 28% / 53% 处，
 * 换算成频率正好是 F1≈660、F2≈1540、F3≈2900 —— 线性轴成立。
 * 用对数轴反推会得出 F1≈83 Hz，不可能。
 *
 * （早先这份注释写的是"对数刻度"，是笔误 —— 实现一直是线性的。）
 *
 * ## 为什么点要画在谱上
 *
 * 点落在谱的**峰**上，说明这个读数是对的；
 * 点落在一个谷里，说明读数有问题（阶数不够、窗不对、信号太弱）。
 * 只看数字永远判断不出来这一点。
 */
@Composable
fun SpectrogramView(
    /** 频谱历史。 */
    history: SpectrogramHistory,
    /** 引擎是否在运行。 */
    active: Boolean = true,
    /**
     * 显示窗口（秒）。
     *
     * 跟「回放窗口」设置走 —— 图形上看到的，就是回放会播出来的。
     */
    windowSeconds: Int = AnalysisTiming.DEFAULT_DISPLAY_SECONDS,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current
    val measurer = rememberTextMeasurer()

    // 像素缓冲：每列 bins 个像素，最新的一列在最右边。
    //
    // 用 IntArray 而不是 Bitmap 当源，是为了能直接改单列；
    // 每帧再整块 setPixels 回 Bitmap（一次 JNI 调用，比逐列 setPixels 快得多）。
    // 可见的列数 = 窗口该有多少列。
    val visibleColumns = remember(windowSeconds) {
        AnalysisTiming.columnsFor(windowSeconds)
    }
    val state = remember(history, visibleColumns) {
        SpectrogramState(history, visibleColumns)
    }
    // 窗口变了 → 新的滚动缓冲是空的 → 从历史重建一次，
    // 不然屏幕会黑一片直到新数据填满。
    LaunchedEffect(state) {
        state.rebuildFromHistory()
    }

    val tick = remember { mutableLongStateOf(0L) }
    LaunchedEffect(active) {
        if (!active) {
            tick.longValue++
            return@LaunchedEffect
        }
        var last = 0L
        while (true) {
            withFrameNanos {
                if (it - last >= SPECTRO_FRAME_INTERVAL_NS) {
                    last = it
                    tick.longValue++
                }
            }
        }
    }

    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            @Suppress("UNUSED_EXPRESSION")
            tick.longValue

            // 把新到的列搬进像素缓冲
            state.pull()

            val left = 30.dp.toPx()
            val bottom = 14.dp.toPx()
            val top = 2.dp.toPx()
            val w = size.width - left - 4.dp.toPx()
            val h = size.height - bottom - top
            if (w <= 0f || h <= 0f) return@Canvas

            // ---- 频谱底图 ----
            //
            // 先铺一层黑底 —— 没有数据的地方也是黑的（像真的频谱仪），
            // 而不是露出卡片的白底。
            drawRect(
                color = Color.Black,
                topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(w, h),
            )
            state.bitmap.setPixels(
                state.scroll.pixels, 0, visibleColumns, 0, 0,
                visibleColumns, state.scroll.bins,
            )
            drawImage(
                image = state.bitmap.asImageBitmap(),
                srcOffset = androidx.compose.ui.unit.IntOffset(0, 0),
                srcSize = androidx.compose.ui.unit.IntSize(visibleColumns, state.scroll.bins),
                dstOffset = androidx.compose.ui.unit.IntOffset(left.roundToInt(), top.roundToInt()),
                dstSize = androidx.compose.ui.unit.IntSize(w.roundToInt(), h.roundToInt()),
            )

            // ---- 频率轴 ----
            fun yOf(hz: Float): Float {
                if (hz < FREQ_MIN || hz > FREQ_MAX) return Float.NaN
                val t = (hz - FREQ_MIN) / (FREQ_MAX - FREQ_MIN)
                return top + h - t * h
            }

            val marks = listOf(500f, 1000f, 2000f, 3000f, 4000f, 5000f)
            for (hz in marks) {
                val y = yOf(hz)
                drawLine(
                    color = palette.grid.copy(alpha = 0.30f),
                    start = Offset(left, y),
                    end = Offset(left + w, y),
                    strokeWidth = 1f,
                )
                val label = if (hz >= 1000f) "${(hz / 1000f).roundToInt()}k" else "${hz.toInt()}"
                drawText(
                    measurer,
                    label,
                    topLeft = Offset(0f, y - 5.dp.toPx()),
                    style = TextStyle(fontSize = 8.sp, color = palette.axisLabel.copy(alpha = 0.75f)),
                )
            }

            // ---- F1 / F2 / F3 轨迹 ----
            //
            // 两套线，**样式必须一眼分得开**：
            //
            // | 样式 | 是什么 | 为什么 |
            // |---|---|---|
            // | **点**（+ 极淡的连线） | **原始逐帧值** | 和频谱列**严格同帧** —— 点落在哪一列的峰上，就是那一帧的峰 |
            // | **虚线** | **平滑后的值** | 和大数字读数同源，读数要稳 |
            //
            // 以前这里画的是**平滑值**：跟踪器 + 25 帧中位数（≈ 400 ms 窗，
            // 延迟约 12 帧 ≈ 190 ms），而频谱列没有任何滞后 ——
            // 于是换音时轨迹点落在谱的**前面**约 190 ms，
            // 也就是落在**错误的那一列 / 那一个峰**上。
            //
            // F1 粉、F2 蓝、F3 灰 —— 同色的话分不清谁是谁。
            clipRect(left, top, left + w, top + h) {
                // 平滑读数（虚线）：和大数字一致
                drawTrack(
                    values = state.scroll.f1SmoothTrack,
                    color = palette.trace.copy(alpha = 0.85f),
                    yOf = ::yOf,
                    left = left,
                    w = w,
                    style = TrackStyle.DASHED,
                )
                drawTrack(
                    values = state.scroll.f2SmoothTrack,
                    color = palette.traceSecondary.copy(alpha = 0.85f),
                    yOf = ::yOf,
                    left = left,
                    w = w,
                    style = TrackStyle.DASHED,
                )
                // 原始逐帧读数（点）：和频谱列同帧
                drawTrack(
                    values = state.scroll.f3Track,
                    color = palette.axisLabel.copy(alpha = 0.6f),
                    yOf = ::yOf,
                    left = left,
                    w = w,
                    style = TrackStyle.DOTS,
                )
                drawTrack(
                    values = state.scroll.f1Track,
                    color = palette.trace,
                    yOf = ::yOf,
                    left = left,
                    w = w,
                    style = TrackStyle.DOTS,
                )
                drawTrack(
                    values = state.scroll.f2Track,
                    color = palette.traceSecondary,
                    yOf = ::yOf,
                    left = left,
                    w = w,
                    style = TrackStyle.DOTS,
                )
            }

            // ---- 图例：哪条是哪条 ----
            //
            // 不写的话用户会把虚线当成"读数"、把点当成"噪声"。
            drawLegend(measurer, left, top, palette)

            // ---- 当前值（放大一点，在最右端）----
            //
            // 用**平滑后**的值 —— 和旁边的大数字读数是同一个数，
            // 不能一个用原始一个用平滑（那就成了「两页显示的不是同一个瞬间」）。
            val curF1 = state.scroll.currentSmoothF1
            val curF2 = state.scroll.currentSmoothF2
            if (curF1 > 0f) {
                val y = yOf(curF1)
                if (!y.isNaN()) {
                    drawCircle(palette.trace.copy(alpha = 0.25f), 9.dp.toPx(), Offset(left + w, y))
                    drawCircle(palette.trace, 4.dp.toPx(), Offset(left + w, y))
                }
            }
            if (curF2 > 0f) {
                val y = yOf(curF2)
                if (!y.isNaN()) {
                    drawCircle(palette.traceSecondary.copy(alpha = 0.25f), 9.dp.toPx(), Offset(left + w, y))
                    drawCircle(palette.traceSecondary, 4.dp.toPx(), Offset(left + w, y))
                }
            }

            // ---- 时间轴 ----
            val axisY = top + h
            drawLine(
                color = palette.grid.copy(alpha = 0.25f),
                start = Offset(left, axisY),
                end = Offset(left + w, axisY),
                strokeWidth = 1f,
            )
            drawText(
                measurer,
                "现在",
                topLeft = Offset(
                    (left + w - measurer.measure("现在", TextStyle(fontSize = 9.sp)).size.width)
                        .coerceAtLeast(left),
                    axisY + 1.dp.toPx(),
                ),
                style = TextStyle(fontSize = 9.sp, color = palette.axisLabel),
            )
            // 左边标一下时间跨度 —— 跟显示窗口一致。
            //
            // 以前是写死的「8 秒前」，而实际是 480 列 ÷ 62.147 列/秒 = 7.7 秒，
            // 标得比实际长。现在列数是按窗口算的，标注也就准了。
            drawText(
                measurer,
                "$windowSeconds 秒前",
                topLeft = Offset(left, axisY + 1.dp.toPx()),
                style = TextStyle(fontSize = 9.sp, color = palette.axisLabel.copy(alpha = 0.7f)),
            )

            // 频率单位放在纵轴**最下面**那格空白里
            // （500 Hz 刻度以下没有别的标签）。
            drawText(
                measurer,
                "Hz",
                topLeft = Offset(
                    2.dp.toPx(),
                    top + h - 9.dp.toPx(),
                ),
                style = TextStyle(fontSize = 8.sp, color = palette.axisLabel.copy(alpha = 0.75f)),
            )
        }
    }
}

/**
 * 轨迹线的画法。
 *
 * 为什么要三种：图上同时有「原始逐帧」和「平滑读数」两条信息，
 * 画法**必须一眼分得开**，否则用户会把平滑线当成真实读数。
 */
private enum class TrackStyle {
    /** 连续实线。 */
    LINE,

    /** 虚线（平滑读数）。 */
    DASHED,

    /** 点（原始逐帧读数）—— 点落在谱的峰上，一眼能看出对不对。 */
    DOTS,
}

/**
 * 画一条轨迹线。
 *
 * 没有测到的列（值为 0）会**断开线段** ——
 * 静音的地方不该连着一条线，不然看起来像一直在发某个音。
 *
 * @param values 每列的频率（0 表示没测到）
 * @param color 线的颜色
 * @param yOf 频率 → 纵坐标
 */
private fun DrawScope.drawTrack(
    values: FloatArray,
    color: Color,
    yOf: (Float) -> Float,
    left: Float,
    w: Float,
    style: TrackStyle = TrackStyle.LINE,
) {
    var path: Path? = null
    val stroke = Stroke(width = 1.6.dp.toPx())
    val dotRadius = 1.3.dp.toPx()
    for (x in values.indices) {
        val hz = values[x]
        if (hz <= 0f) {
            // 断开
            path?.let {
                drawPath(it, color, style = stroke)
                path = null
            }
            continue
        }
        val y = yOf(hz)
        if (y.isNaN()) {
            path?.let {
                drawPath(it, color, style = stroke)
                path = null
            }
            continue
        }
        val px = left + (x.toFloat() + 0.5f) / values.size * w
        if (style == TrackStyle.DOTS) {
            // 原始逐帧读数：画点，不画线 ——
            // 连线会让人以为帧与帧之间是连续的，而实际上每列都是独立的读数。
            drawCircle(color, dotRadius, Offset(px, y))
            continue
        }
        if (path == null) {
            path = Path().apply { moveTo(px, y) }
        } else {
            path.lineTo(px, y)
        }
    }
    path?.let {
        if (style == TrackStyle.DASHED) {
            // 虚线：和平滑读数的线条明显区分开
            drawPath(
                it,
                color,
                style = Stroke(
                    width = 1.6.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 5f), 0f),
                ),
            )
        } else {
            drawPath(it, color, style = stroke)
        }
    }
}

/**
 * 图例：说清楚「点」和「虚线」分别是什么。
 *
 * 没有它，用户会把平滑线当成真实读数 —— 而平滑线滞后约 190 ms，
 * 换音时它落在谱的前面，那正是这个 bug 的样子。
 */
private fun DrawScope.drawLegend(
    measurer: TextMeasurer,
    left: Float,
    top: Float,
    palette: VoicePalette,
) {
    val style = TextStyle(fontSize = 8.sp, color = palette.axisLabel.copy(alpha = 0.85f))
    val text = "● 逐帧原始　┄ 平滑读数"
    val w = measurer.measure(text, style).size.width
    // 放在绘图区左上角（谱是深色的，浅色字看得清）
    val x = left + 4.dp.toPx()
    val y = top + 2.dp.toPx()
    drawText(measurer, text, topLeft = Offset(x, y), style = style)
}

/**
 * 频谱图的绘制状态。
 *
 * 滚动逻辑在 [SpectrogramScroll] 里（纯逻辑，可单元测试），
 * 这里只负责把像素刷到 Bitmap 上。
 */
private class SpectrogramState(
    private val history: SpectrogramHistory,
    /** 可见的列数（= 显示窗口该有多少列）。 */
    visibleColumns: Int,
) {
    /** 滚动缓冲。 */
    val scroll = SpectrogramScroll(visibleColumns, history.bins)

    /** 绘图目标。 */
    val bitmap: Bitmap = Bitmap.createBitmap(visibleColumns, history.bins, Bitmap.Config.ARGB_8888)

    /** 已经处理到的列序号。 */
    private var lastColumn = 0L

    // 缓冲按**实际频点数**分配，不写死 ——
    // 频点数变了而缓冲没变的话，`copyNew` 就会写越界。
    private val maxColumns = visibleColumns
    private val grayBuf = ByteArray(maxColumns * history.bins)
    private val f1Buf = FloatArray(maxColumns)
    private val f2Buf = FloatArray(maxColumns)
    private val f3Buf = FloatArray(maxColumns)
    private val f1SmoothBuf = FloatArray(maxColumns)
    private val f2SmoothBuf = FloatArray(maxColumns)
    private val timeBuf = LongArray(maxColumns)

    /**
     * 刚建好时要**从历史里重建**一遍。
     *
     * 用户把窗口从 10 秒改成 30 秒时，新建的滚动缓冲是空的 ——
     * 不重建的话屏幕上会是一片黑，
     * 要等新的数据一列一列填满（30 秒）才恢复。
     *
     * 重建只做一次，之后走正常的增量路径。
     */
    fun rebuildFromHistory() {
        val n = history.copyLast(
            maxColumns, grayBuf, f1Buf, f2Buf, f3Buf, f1SmoothBuf, f2SmoothBuf, timeBuf,
        )
        scroll.reset()
        if (n > 0) {
            scroll.push(grayBuf, f1Buf, f2Buf, f3Buf, f1SmoothBuf, f2SmoothBuf, n)
        }
        lastColumn = history.lastColumn
    }

    /** 把新到的列搬进缓冲。 */
    fun pull() {
        val n = history.copyNew(
            lastColumn, grayBuf, f1Buf, f2Buf, f3Buf, f1SmoothBuf, f2SmoothBuf, timeBuf,
        )
        if (n <= 0) return
        lastColumn = history.lastColumn
        scroll.push(grayBuf, f1Buf, f2Buf, f3Buf, f1SmoothBuf, f2SmoothBuf, n)
    }
}
