package com.vera.pinkvoice.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseIn
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.audio.PitchHistory
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.PitchStats
import com.vera.pinkvoice.audio.VoiceBand
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.vera.pinkvoice.audio.VoiceBands
import kotlin.math.ln
import kotlin.math.roundToInt

/** 曲线重绘间隔：20 fps。曲线是慢变量，再快也看不出差别。 */
private const val CURVE_FRAME_INTERVAL_NS = 50_000_000L

/**
 * 实时音高曲线。
 *
 * 纵轴为对数频率轴，横轴为时间；背景色带标出男声 / 中性 / 女声参考音域，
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
    /**
     * 点左边音名时的回调（参数是 MIDI 号）。
     *
     * null = 不可点（默认）。
     *
     * ## 可点的音
     *
     * 左轴会标出自然音和升号（F#3…）。视野拉得很宽、标签放不下时，
     * 升号的名字会先藏起来，但仍然可按到最近的半音。
     */
    onNoteTap: ((Int) -> Unit)? = null,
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

    // 按住的音名（MIDI 号；-1 = 没按着）。
    //
    // 只在**静态层**里读（画按下的底色），
    // 所以按下去只重画那一层，不带动动态层重画曲线。
    var pressedNote by remember { mutableIntStateOf(-1) }

    // 正在响的那个音（MIDI 号；-1 = 没有）。
    //
    // 参考音一响，就把**它那一整条格子**点亮再淡出 ——
    // 像钢琴键被按下去又弹起来。手指离开后高亮还在，
    // 所以用户知道自己刚刚听到的是哪个音。
    var litNote by remember { mutableIntStateOf(-1) }
    val litAlpha = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    Box(
        modifier
            .transformable(transformState)
            .onSizeChanged { plotHeight.intValue = it.height }
            // 整块格子都能点：点哪儿就播「最近的半音」。
            // 这里**只观察、不消费**指针事件 —— 位移超过 touchSlop
            // 就当成平移 / 捏合交给上面的 transformable，所以不会
            // 像盖一层 detectTapGestures 那样把滑动吃掉。
            .pointerInput(range, onNoteTap) {
                if (onNoteTap == null) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val plotH = (size.height - BOTTOM_LABEL_DP.toPx()).coerceAtLeast(1f)
                    val tapped = noteAtAxisY(
                        down.position.y,
                        plotH,
                        range.min,
                        range.max,
                    )
                    pressedNote = tapped ?: -1
                    var moved = false
                    var multiTouch = false
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1) multiTouch = true
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                           if (!moved && !multiTouch && tapped != null) {
                                // 点亮这一格：**先按住**（琴声还在响），
                                // 再缓缓放开 —— 像钢琴键被按下再弹起。
                                // 之前是一上来就淡出，0.7 s 就没了，
                                // 用户反馈「一闪就没了」。
                               litNote = tapped
                               scope.launch {
                                    litAlpha.snapTo(1f)
                                    delay(LIT_HOLD_MS.toLong())
                                    litAlpha.animateTo(
                                        0f,
                                        tween(
                                            durationMillis = LIT_FADE_MS,
                                            // 慢起快收：亮着的时候多亮一会儿，
                                            // 别一开始就暗下去。
                                            easing = EaseIn,
                                        ),
                                    )
                                    litNote = -1
                                }
                                onNoteTap(tapped)
                            }
                            break
                        }
                        if ((change.position - down.position).getDistance() >
                            viewConfiguration.touchSlop
                        ) {
                            moved = true
                        }
                    }
                    pressedNote = -1
                }
            },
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

            // ---- 正在响的音：整条格子点亮（钢琴键被按下的样子） ----
            //
            // 画在色带之上、半音网格之下 —— 网格线还看得见，
            // 高亮像从底下透出来，而不是盖住一切。
            val lit = litNote
            val litA = litAlpha.value
            if (lit >= 0 && litA > 0.01f) {
                val hz = PitchMath.midiToHz(lit).toFloat()
                val y = yFor(hz, plotH, fMin, fMax)
                val color = bandColorOf(hz, palette)
                val half = 11.dp.toPx()
                // 上下渐隐：中间亮、两边淡，像被点亮的一条横带。
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            color.copy(alpha = 0.42f * litA),
                            Color.Transparent,
                        ),
                        startY = y - half,
                        endY = y + half,
                    ),
                    topLeft = Offset(plotLeft, y - half),
                    size = Size(plotWidth, half * 2f),
                )
                // 音所在的那条线最亮 —— 一眼看到是哪个半音。
                drawLine(
                    color = color.copy(alpha = 0.95f * litA),
                    start = Offset(plotLeft, y),
                    end = Offset(plotRight, y),
                    strokeWidth = 2.5f,
                )
            }

            // 半音网格：每半音一条淡线，看得出当前唱在哪个音级。
            //
            // 强度只有两档：八度线明显一点，半音线更淡。
            //
            // 早先还分"在音域色带里 / 不在"两档，现在去掉了——色带改成
            // **整片铺满**之后（下面男声、中间中性、上面女声），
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
            // 标签按所在音域着色：女声区粉色、中性区粉色、男声区蓝色。
            //
            // 左轴**只标自然音**（升号全标出来太挤、太丑）。
            // 但整块格子可点（见上面的 pointerInput）—— 升号的格子
            // 也按得到它自己的半音。
            for (midi in midiRange(fMin, fMax)) {
                if (!isWholeTone(midi)) continue
                val hz = PitchMath.midiToHz(midi)
                val y = yFor(hz.toFloat(), plotH, fMin, fMax)
                val color = bandColorOf(hz.toFloat(), palette)
                val isOctave = midi % 12 == 0

                // 底色块的高度/位置用 **dp**，不能用原始像素。
                //
                // 原来写死 `y - 8f` 和 15 px —— 而 10 sp 的字在 2.8 倍密度下
                // 有 28 px 高，15 px 的底色只剩字顶上的一条边，
                // 看着像「画坏了」（用户反馈「音阶这里展示有问题」）。
                //
                // iOS 那边是 `lineY - 8` / `height: 15` **点**，点跟字号同量纲，
                // 底色正好盖住整个音名 —— 这才是本来的意图。
                val nameBoxTop = y - 8.dp.toPx()
                val nameBoxHeight = 15.dp.toPx()

                // 按下的那个音名垫一块底色 —— 让「这里能点」看得见。
                //
                // 底色用**这个音所在参考区的颜色**（[color]），不用固定的粉 ——
                // 左轴的语义是「男声蓝 / 中性 / 女声粉」，底色块写死粉的话，
                // 在男声区按一个音，底色却是粉的，看着像那个音被标错了区
                // （用户反馈「E3 及以下音阶也是粉色的，应该是蓝色」）。
                if (pressedNote == midi) {
                    drawRoundRect(
                        color = color.copy(alpha = 0.22f),
                        topLeft = Offset(0f, nameBoxTop),
                        size = Size(LEFT_AXIS_DP.toPx(), nameBoxHeight),
                        cornerRadius = CornerRadius(4f),
                    )
                }

                // 正在响的那个音名也垫一块底色（随高亮淡出）。
                if (lit == midi && litA > 0.01f) {
                    drawRoundRect(
                        color = color.copy(alpha = 0.22f * litA),
                        topLeft = Offset(0f, nameBoxTop),
                        size = Size(LEFT_AXIS_DP.toPx(), nameBoxHeight),
                        cornerRadius = CornerRadius(4f),
                    )
                }

                // 音名要**垂直居中**在它那条线上。
                //
                // `drawText(topLeft = …)` 把文字的**顶边**放在那个坐标上 ——
                // 原来写死 `y - 7f`，于是每个音名都吊在自己那条线的下面，
                // 线从字的顶上穿过去，看着像「音名和线对不齐」。
                //
                // iOS 那边是 `anchor: .leading`（本来就居中），所以这是
                // 两端对齐的问题，不是设计意图。
                val nameStyle = TextStyle(
                    fontSize = 10.sp,
                    color = color,
                    fontWeight = if (isOctave) FontWeight.Bold else FontWeight.Normal,
                )
                val nameSize = textMeasurer.measure(
                    PitchMath.midiToName(midi),
                    nameStyle,
                ).size
                drawLabel(
                    textMeasurer = textMeasurer,
                    text = PitchMath.midiToName(midi),
                    x = 0f,
                    y = y - nameSize.height / 2f,
                    style = nameStyle,
                )
                // 频率右对齐到画布右边缘
                val hzText = hz.roundToInt().toString()
                val hzStyle = TextStyle(fontSize = 9.sp, color = palette.axisLabel)
                val hzSize = textMeasurer.measure(
                    hzText,
                    hzStyle,
                ).size
                drawLabel(
                    textMeasurer = textMeasurer,
                    text = hzText,
                    x = size.width - hzSize.width,
                    y = y - hzSize.height / 2f,
                    style = hzStyle,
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
                    val rms = outRms[i]
                    val x = plotLeft + plotWidth *
                        ((t - startNs).toFloat() / (windowMs * 1_000_000f)).coerceIn(0f, 1f)
                    // 与读数卡（VoiceScreen）和窗口统计（PitchHistory.statsIn）共用可听门限，
                    // 避免静音时 -68 dBFS 的环境嗡声画成幽灵线（对齐 iOS PitchCurveView）。
                    if (!PitchStats.isAudible(hz, cl, rms)) {
                        started = false
                        continue
                    }
                    // 纵坐标不做钳制，改由绘图区 clipRect 裁剪（对齐 iOS）：
                    // 避免超出当前视野的音高（如默认 90–300 Hz 视野外的 350 Hz）被压在顶边画成假横线。
                    val y = yForUnclamped(hz, plotH, fMin, fMax)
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
                clipRect(left = plotLeft, top = 0f, right = plotRight, bottom = plotH) {
                    // 底下垫一层宽而淡的描边，做出发光感
                    drawPath(
                        path = path,
                        color = palette.trace.copy(alpha = 0.18f),
                        style = Stroke(
                            width = 9.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                    drawPath(
                        path = path,
                        color = palette.trace,
                        style = Stroke(
                            width = 2.6.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }

            // 时间轴标注画在卡片底部的信息条里（不在这里）——
            // 绘图区下面已经留了位置，标在这里会把曲线压住。

            // 窗口平均音高参考线：练声时能一眼看出"我整体在多高"
            //
            // 颜色跟着它所在的参考区走：女声区粉色、中性区粉色、男声区蓝色。
            // 这样虚线和背景色带、左侧音名、
            // 右上角的大音名是同一套语义，不用再解释"这个蓝是什么意思"。
            // 超出当前视野时不强行钳到上/下边缘（避免「读数 F4 350 Hz、虚线却贴在 D4 300 Hz」）。
            if (avgHz != null && avgHz in fMin..fMax) {
                val y = yForUnclamped(avgHz, plotH, fMin, fMax)
                drawLine(
                    color = bandColorOf(avgHz, palette).copy(alpha = 0.55f),
                    start = Offset(plotLeft, y),
                    end = Offset(plotRight, y),
                    strokeWidth = 1.2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(
                        // 虚线段也跟着 dp 走 —— 线宽是 dp，虚线却是像素，
                        // 高密度屏上虚线会短得看不出是虚线。
                        floatArrayOf(10f.dp.toPx(), 6f.dp.toPx()),
                        phase = 0f,
                    ),
                )
            }

            if (replayProgress != null) {
                // 回放游标：在冻结的曲线上画一根竖线，按已播放进度从左往右走。
                val cursorX = plotLeft + plotWidth * replayProgress.coerceIn(0f, 1f)
                drawLine(
                    color = palette.trace,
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
                if (heard != null &&
                    PitchStats.isAudible(heard.hz, heard.clarity, heard.rms) &&
                    heard.hz in fMin..fMax
                ) {
                    val y = yForUnclamped(heard.hz, plotH, fMin, fMax)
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
 * 绘图区里某个 y 坐标对应哪个音名（整块格子区域可点，不只左轴）。
 *
 * 取**最近的那个半音** —— 标签之间有缝，点缝里也给出个答案，
 * 比「点不中，什么都没发生」好用。
 *
 * @return MIDI 号；不在音域里时返回 null。
 */
internal fun noteAtAxisY(
    y: Float,
    plotHeight: Float,
    fMin: Float,
    fMax: Float,
): Int? {
    val lo = kotlin.math.ceil(PitchMath.hzToMidi(fMin.toDouble())).toInt()
    val hi = kotlin.math.floor(PitchMath.hzToMidi(fMax.toDouble())).toInt()
    var best: Int? = null
    var bestDistance = Float.MAX_VALUE
    for (midi in lo..hi) {
        val hz = PitchMath.midiToHz(midi).toFloat()
        if (hz < fMin || hz > fMax) continue
        val distance = kotlin.math.abs(yFor(hz, plotHeight, fMin, fMax) - y)
        if (distance < bestDistance) {
            bestDistance = distance
            best = midi
        }
    }
    return best
}

/**
 * 音域标签的纵向位置（文字顶边）。
 *
 * 用户要求标签**固定**在绘图区最上 / 最下侧，不再跟着 165 / 185 的分界跑：
 * 「女声」永远在最上侧，「男声」永远在最下侧；「中性」不画标签。
 *
 * @param band 要算哪个参考区的标签
 * @param height 绘图区高度（px）
 * @param labelHeight 文字高度（px）
 * @param gap 与绘图区上 / 下边缘的间距（px）
 * @return 标签顶边的 y；Transition 不再显示标签时返回 null
 */
internal fun bandLabelY(
    band: VoiceBand,
    height: Float,
    labelHeight: Float,
    gap: Float,
): Float? {
    val y = when (band) {
        VoiceBand.Female -> gap
        VoiceBand.Male -> height - gap - labelHeight
        VoiceBand.Transition -> return null
    }
    return y.coerceIn(0f, (height - labelHeight).coerceAtLeast(0f))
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
    // 背景渐变的可见范围更宽：160–190 Hz（各外扩 5 Hz）。
    val gradientStartY = yFor(VoiceBands.TRANSITION_GRADIENT_START_HZ.toFloat(), height, fMin, fMax)
    val gradientEndY = yFor(VoiceBands.TRANSITION_GRADIENT_END_HZ.toFloat(), height, fMin, fMax)

    // 色带是**无限延伸**的：下面整片男声区浅蓝，上面整片女声区浅粉，
    // 160–190 Hz 是蓝 → 粉的渐变（比判定边界宽；图上不再写「中性」标签）。
    //
    // 之前色带是有限区间（82–147 / 147–255），滑到 255 Hz 以上时
    // 两个色带都在视野外，整个绘图区变成一片空白——看着像坏了。
    // 现在色带只回答"这里在哪个参考区"，三段的边界固定。
    drawRect(
        color = palette.femaleBand,
        topLeft = Offset(left, 0f),
        size = Size(width, gradientEndY),
    )
    // 中间带：从上端 190 Hz 的粉渐变到下端 160 Hz 的蓝。
    // 色标两端的颜色和相邻平色带相同，所以上下衔接没有台阶。
    val transitionHeight = gradientStartY - gradientEndY
    if (transitionHeight > 0f) {
        drawRect(
            brush = Brush.verticalGradient(
                colors = palette.transitionBandStops,
                startY = gradientEndY,
                endY = gradientStartY,
            ),
            topLeft = Offset(left, gradientEndY),
            size = Size(width, transitionHeight),
        )
    }
    drawRect(
        color = palette.maleBand,
        topLeft = Offset(left, gradientStartY),
        size = Size(width, (height - gradientStartY).coerceAtLeast(0f)),
    )
    // 音域标签固定在最上 / 最下侧，不再跟着 165 / 185 的分界跑到中间；
    // 「中性」标签已按用户要求删掉。bandLabelY 仍把位置夹在画布内。
    val labelHeight = 11f.dp.toPx()
    val gap = 4f.dp.toPx()
    bandLabelY(
        VoiceBand.Female, height, labelHeight, gap,
    )?.let { labelY ->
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
    bandLabelY(
        VoiceBand.Male, height, labelHeight, gap,
    )?.let { labelY ->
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

/**
 * 参考音高亮的两个时长（毫秒）。
 *
 * 按住 [LIT_HOLD_MS]：琴声还在响（采样 0.6 s），键就按着，亮着别动。
 * 淡出 [LIT_FADE_MS]：缓缓松开。
 *
 * 之前只有一段 0.7 s 的淡出，一上来就在变暗，用户反馈「一闪就没了」。
 * 现在的节奏和 iOS 版一致（那边用定时器推进，见 `PitchCurveView`）。
 */
private const val LIT_HOLD_MS = 800
private const val LIT_FADE_MS = 1200

/** 自然音的半音偏移（C D E F G A B）；升号在空间够时也显示。 */
private val NATURAL_PITCH_CLASSES = intArrayOf(0, 2, 4, 5, 7, 9, 11)

private fun isWholeTone(midi: Int): Boolean = midi % 12 in NATURAL_PITCH_CLASSES

/** 落在 [fMin, fMax] 内的所有半音的 MIDI 号。 */
private fun midiRange(fMin: Float, fMax: Float): IntRange {
    val lo = kotlin.math.ceil(PitchMath.hzToMidi(fMin.toDouble())).toInt()
    val hi = kotlin.math.floor(PitchMath.hzToMidi(fMax.toDouble())).toInt()
    return lo..hi
}

/**
 * 某个频率所在参考区的标签色。
 *
 * 和色带、和共享核心的 [VoiceBands.bandOf] 完全一致：
 * 165 Hz 以下男声蓝、165–185 Hz 中性区粉、185 Hz 及以上女声粉。
 * 整条频率轴都有颜色，不再有"带外灰色"。
 *
 * 坐标轴刻度和读数卡的大音名共用这个判定，两处颜色永远一致。
 */
internal fun bandColorOf(hz: Float, palette: VoicePalette): Color =
    when (VoiceBands.bandOf(hz.toDouble())) {
        VoiceBand.Male -> palette.primaryInk
        VoiceBand.Transition -> palette.transitionInk
        VoiceBand.Female -> palette.trace
    }

/** 对数频率轴（带 [fMin]..[fMax] 钳制，用于色带分界与视野内刻度定位）：频率越高越靠上。 */
internal fun yFor(hz: Float, height: Float, fMin: Float, fMax: Float): Float {
    val l = ln(hz.coerceIn(fMin, fMax).toDouble())
    val t = ((l - ln(fMin.toDouble())) / (ln(fMax.toDouble()) - ln(fMin.toDouble()))).toFloat()
    return height - t * height
}

/** 对数频率轴（不钳制，配合画布 `clipRect` 绘制曲线本体，对齐 iOS `PitchCurveView`）。 */
internal fun yForUnclamped(hz: Float, height: Float, fMin: Float, fMax: Float): Float {
    val lo = ln(fMin.toDouble())
    val hi = ln(fMax.toDouble())
    if (hi <= lo || !(hz > 0f)) return 0f
    val t = ((ln(hz.toDouble()) - lo) / (hi - lo)).toFloat()
    return height - t * height
}
