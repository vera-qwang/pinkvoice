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
            state.bitmap.setPixels(state.pixels, 0, VISIBLE_COLUMNS, 0, 0, VISIBLE_COLUMNS, state.bins)
            drawImage(
                image = state.bitmap.asImageBitmap(),
                srcOffset = androidx.compose.ui.unit.IntOffset(0, 0),
                srcSize = androidx.compose.ui.unit.IntSize(VISIBLE_COLUMNS, state.bins),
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
                    values = state.f1Track,
                    color = palette.trace,
                    yOf = ::yOf,
                    left = left,
                    w = w,
                )
                drawTrack(
                    values = state.f2Track,
                    color = palette.traceSecondary,
                    yOf = ::yOf,
                    left = left,
                    w = w,
                )
            }

            // ---- 当前值（放大一点，在最右端）----
            val curF1 = state.currentF1
            val curF2 = state.currentF2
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
 * 频谱图的滚动缓冲。
 *
 * ## 像素怎么排
 *
 * **`Bitmap.setPixels` 是按行读的**（stride = 一行的像素数）。
 * 所以缓冲必须按**行优先**排：一行 = 一个频点，行里从左到右是时间。
 *
 * （第一版按列排的，结果图被打乱 —— 看着像「只有最底下有东西」，
 * 其实是把整个图打乱了。）
 *
 * 纵向还要**翻转**：Bitmap 的第 0 行画在屏幕顶部，
 * 而我们的第 0 个频点是**最低频率**，应该画在底部。
 *
 * ## 滚动
 *
 * 每来一个新列，整块右移一列。
 * 用 [System.arraycopy]（底层 memmove）：480 × 117 个 int ≈ 225 KB，
 * 每次约 20 µs，每秒 60 次完全负担得起。
 */
private class SpectrogramState(private val history: SpectrogramHistory) {
    val bins: Int = history.bins

    /** 像素缓冲（行优先）：第 r 行 = 频点 (bins−1−r)，即从高频到低频。 */
    val pixels = IntArray(VISIBLE_COLUMNS * bins)

    /** 每列的 F1（Hz）。 */
    val f1Track = FloatArray(VISIBLE_COLUMNS)

    /** 每列的 F2（Hz）。 */
    val f2Track = FloatArray(VISIBLE_COLUMNS)

    /** 绘图目标。 */
    val bitmap: Bitmap = Bitmap.createBitmap(VISIBLE_COLUMNS, bins, Bitmap.Config.ARGB_8888)

    /** 已经处理到的列序号。 */
    private var lastColumn = 0L

    /** 当前值（最新一列的 F1/F2）。 */
    var currentF1 = 0f
        private set
    var currentF2 = 0f
        private set

    private val grayBuf = ByteArray(512 * 256)
    private val f1Buf = FloatArray(512)
    private val f2Buf = FloatArray(512)
    private val timeBuf = LongArray(512)

    /** 把新到的列搬进缓冲。 */
    fun pull() {
        val n = history.copyNew(lastColumn, grayBuf, f1Buf, f2Buf, timeBuf)
        if (n <= 0) return
        lastColumn = history.lastColumn

        // 左移 n 列（每一行单独移）。
        //
        // 时间从左往右走，**最新的在右边**。
        // 所以新数据进来时，老数据要往**左**挤，最老的从左边掉出去。
        //
        // （早先写成右移，结果每来一帧就把最右边那列顶掉 ——
        //  屏幕上永远只有几列，越新越亮，看不出时间轴。）
        val shift = minOf(n, VISIBLE_COLUMNS - 1)
        for (r in 0 until bins) {
            System.arraycopy(
                pixels, r * VISIBLE_COLUMNS + shift,
                pixels, r * VISIBLE_COLUMNS,
                VISIBLE_COLUMNS - shift,
            )
        }
        // F1/F2 轨迹同样左移
        System.arraycopy(f1Track, shift, f1Track, 0, VISIBLE_COLUMNS - shift)
        System.arraycopy(f2Track, shift, f2Track, 0, VISIBLE_COLUMNS - shift)

        // 新列写到最右边
        for (k in 0 until n) {
            val col = VISIBLE_COLUMNS - n + k
            val src = k * bins
            for (b in 0 until bins) {
                val g = grayBuf[src + b].toInt() and 0xFF
                // 纵向翻转：频点 b（b=0 是最低频）放到第 (bins−1−b) 行
                val row = bins - 1 - b
                pixels[row * VISIBLE_COLUMNS + col] =
                    (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
            f1Track[col] = f1Buf[k]
            f2Track[col] = f2Buf[k]
        }
        currentF1 = f1Buf[n - 1]
        currentF2 = f2Buf[n - 1]

    }
}
