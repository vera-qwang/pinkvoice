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
import com.vera.pinkvoice.audio.SpectrogramHistory
import kotlin.math.roundToInt

/** 可见的时间跨度（列数）。列速率约 62/s，所以大约 8 秒。 */
private const val VISIBLE_COLUMNS = 480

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
 * - **背景**：滚动频谱（横轴时间，纵轴频率，**对数**刻度）
 * - **粉点**：F1 和 F2 的轨迹，一列一个点
 *
 * ## 为什么纵轴用对数刻度
 *
 * 语音的频谱在低频区信息最密（F1 就在 300–1000 Hz），
 * 线性轴会把那一半压扁。
 *
 * 对数轴还有一个好处：**F1 和 F2 的相对移动看起来一样** ——
 * F1 抬 20% 和 F2 抬 20%，在图上移动的距离一样。
 * 这正是「整体把共振峰空间往前、往上抬」需要的读法。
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
     * 状态文字（显示在图内右上角）。
     *
     * 放在图里而不是图外面，是为了**省掉一整行标题** ——
     * 频谱图能占满整张卡片。
     */
    status: String? = null,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current
    val measurer = rememberTextMeasurer()

    // 像素缓冲：每列 bins 个像素，最新的一列在最右边。
    //
    // 用 IntArray 而不是 Bitmap 当源，是为了能直接改单列；
    // 每帧再整块 setPixels 回 Bitmap（一次 JNI 调用，比逐列 setPixels 快得多）。
    val state = remember(history) {
        SpectrogramState(history)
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
            state.bitmap.setPixels(state.scroll.pixels, 0, VISIBLE_COLUMNS, 0, 0, VISIBLE_COLUMNS, state.scroll.bins)
            drawImage(
                image = state.bitmap.asImageBitmap(),
                srcOffset = androidx.compose.ui.unit.IntOffset(0, 0),
                srcSize = androidx.compose.ui.unit.IntSize(VISIBLE_COLUMNS, state.scroll.bins),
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

            // ---- F1 / F2 轨迹 ----
            //
            // 两条线**画在谱上**：点落在峰上说明读数对，
            // 落在一个谷里说明读数有问题（阶数不够、窗不对、信号太弱）。
            // 光看数字永远判断不出这一点。
            //
            // F1 粉、F2 蓝 —— 同色的话分不清谁是谁。
            clipRect(left, top, left + w, top + h) {
                drawTrack(
                    values = state.scroll.f1Track,
                    color = palette.trace,
                    yOf = ::yOf,
                    left = left,
                    w = w,
                )
                drawTrack(
                    values = state.scroll.f2Track,
                    color = palette.traceSecondary,
                    yOf = ::yOf,
                    left = left,
                    w = w,
                )
            }

            // ---- 当前值（放大一点，在最右端）----
            val curF1 = state.scroll.currentF1
            val curF2 = state.scroll.currentF2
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
            // 左边标一下时间跨度：列速率约 62/s，480 列 ≈ 7.7 秒
            drawText(
                measurer,
                "8 秒前",
                topLeft = Offset(left, axisY + 1.dp.toPx()),
                style = TextStyle(fontSize = 9.sp, color = palette.axisLabel.copy(alpha = 0.7f)),
            )

            // ---- 状态（浮在图内右上角）----
            status?.let { text ->
                // 谱可能是亮的，文字得用亮色 + 半透明底才看得清
                val style = TextStyle(fontSize = 10.sp, color = Color.White.copy(alpha = 0.88f))
                val textW = measurer.measure(text, style).size.width.toFloat()
                val textH = measurer.measure(text, style).size.height.toFloat()
                // 右对齐到绘图区右缘
                val px = left + w - textW - 3.dp.toPx()
                val py = top + 3.dp.toPx()
                drawRect(
                    color = Color.Black.copy(alpha = 0.42f),
                    topLeft = Offset(px - 4.dp.toPx(), py - 1.dp.toPx()),
                    size = androidx.compose.ui.geometry.Size(
                        textW + 7.dp.toPx(),
                        textH + 3.dp.toPx(),
                    ),
                )
                drawText(measurer, text, topLeft = Offset(px, py), style = style)
            }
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
) {
    var path: Path? = null
    val stroke = Stroke(width = 1.6.dp.toPx())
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
        if (path == null) {
            path = Path().apply { moveTo(px, y) }
        } else {
            path.lineTo(px, y)
        }
    }
    path?.let { drawPath(it, color, style = stroke) }
}

/**
 * 频谱图的绘制状态。
 *
 * 滚动逻辑在 [SpectrogramScroll] 里（纯逻辑，可单元测试），
 * 这里只负责把像素刷到 Bitmap 上。
 */
private class SpectrogramState(private val history: SpectrogramHistory) {
    /** 滚动缓冲。 */
    val scroll = SpectrogramScroll(VISIBLE_COLUMNS, history.bins)

    /** 绘图目标。 */
    val bitmap: Bitmap = Bitmap.createBitmap(VISIBLE_COLUMNS, history.bins, Bitmap.Config.ARGB_8888)

    /** 已经处理到的列序号。 */
    private var lastColumn = 0L

    // 缓冲按**实际频点数**分配，不写死 ——
    // 频点数变了而缓冲没变的话，`copyNew` 就会写越界。
    private val maxColumns = 512
    private val grayBuf = ByteArray(maxColumns * history.bins)
    private val f1Buf = FloatArray(maxColumns)
    private val f2Buf = FloatArray(maxColumns)
    private val timeBuf = LongArray(maxColumns)

    /** 把新到的列搬进缓冲。 */
    fun pull() {
        val n = history.copyNew(lastColumn, grayBuf, f1Buf, f2Buf, timeBuf)
        if (n <= 0) return
        lastColumn = history.lastColumn
        scroll.push(grayBuf, f1Buf, f2Buf, n)
    }
}
