package com.vera.pinkvoice.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 细线轨道 + 实心圆钮的滑块。
 *
 * ## 为什么不用 M3 的 `Slider`
 *
 * M3 1.3 的滑块：轨道是粗胶囊，而且**拇指两侧各留一段缺口** ——
 * 于是看着是「色块 + 圆点 + 灰条」三截，很碎。
 * 项目原来把自己画的圆点塞进 M3 的轨道里，缺口还在。
 *
 * 这里整个自己画：一条 4 dp 的细线轨道 + 一个实心圆钮，
 * 跟 iOS 的滑块一个样子（iOS 那边是细轨道 + 白圆钮）。
 *
 * ## 为什么自己画
 *
 * 自己画轨道，就**不用猜 M3 把拇指放在哪** ——
 * 轨道和圆钮用的是同一个 `fraction`，天生对齐；
 * 粗细、颜色、圆角也都能按设计走。
 *
 * ## 交互
 *
 * - 按下就跳到那个位置（点哪儿跳哪儿），拖动跟着手指走；
 * - `steps > 0` 时吸附到最近的档位（比如频率的 10 Hz 一档）；
 * - 整条 44 dp 高 —— 无障碍最小点击区；
 * - 读屏软件能读出当前值，也能直接设值（`setProgress`）。
 */
@Composable
fun PinkSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    accent: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** 档位之间的段数（0 = 连续）。 */
    steps: Int = 0,
    contentDescription: String? = null,
    /** 当前值的文字说明，给读屏软件念。 */
    stateDescription: String? = null,
) {
    val density = LocalDensity.current
    val knobRadius = KNOB_RADIUS
    val knobRadiusPx = with(density) { knobRadius.toPx() }
    val trackHeightPx = with(density) { TRACK_HEIGHT.toPx() }

    Box(
        modifier = modifier
            .fillMaxWidth()
            // 触摸区高度。40 dp —— 比 Material 的 48 dp 小一点，
            // 但滑块横向有几百 dp，够按了；换来的是面板能少滚一屏。
            .height(40.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(value, valueRange)
                if (contentDescription != null) this.contentDescription = contentDescription
                if (stateDescription != null) this.stateDescription = stateDescription
                if (enabled) {
                    setProgress { target ->
                        onValueChange(sliderSnap(target, valueRange, steps))
                        true
                    }
                }
            }
            .pointerInput(enabled, valueRange, steps) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // **先看拖动方向再决定要不要接管**。
                    //
                    // 滑块在设置面板里，而面板本身是竖向滚动的 ——
                    // 如果滑块一上来就吃手势，用户想滚动面板、
                    // 结果手指划过滑块时把滑块拖走了（真机实测：想往下滚，
                    // 上限被拖到了 940 Hz）。
                    //
                    // 所以：**竖向为主的拖动一律还给面板**，横向才归滑块。
                    // 已经横着走了之后就不再改判（免得来回抖）。
                    var claimed = false
                    var decided = false
                    var moved = false
                    var lastX = down.position.x
                    var lastY = down.position.y

                    fun valueAt(x: Float): Float = sliderValueFromX(
                        x,
                        size.width.toFloat(),
                        knobRadiusPx,
                        valueRange,
                        steps,
                    )

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            // 手指抬起来了。**没怎么动过就是「点一下」** ——
                            // 点哪儿跳哪儿。
                            if (!moved) onValueChange(valueAt(down.position.x))
                            break
                        }

                        val dx = change.position.x - lastX
                        val dy = change.position.y - lastY
                        lastX = change.position.x
                        lastY = change.position.y

                        if (!decided) {
                            // 位移太小，看不出方向 —— 先攒着。
                            if (kotlin.math.abs(dx) < TOUCH_SLOP &&
                                kotlin.math.abs(dy) < TOUCH_SLOP
                            ) {
                                continue
                            }
                            decided = true
                            claimed = kotlin.math.abs(dx) > kotlin.math.abs(dy)
                            if (!claimed) {
                                // 竖向 —— 放给外层的滚动容器，这一组手势我们不碰。
                                break
                            }
                            moved = true
                        }

                        if (claimed) {
                            onValueChange(valueAt(change.position.x))
                            change.consume()
                        }
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxWidth().height(40.dp)) {
            val r = knobRadiusPx
            val y = size.height / 2f
            val startX = r
            val endX = (size.width - r).coerceAtLeast(r)
            val knobX = startX + sliderFraction(value, valueRange) * (endX - startX)

            // 轨道（未激活的那一段）
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(startX, y - trackHeightPx / 2f),
                size = Size(endX - startX, trackHeightPx),
                cornerRadius = CornerRadius(trackHeightPx / 2f),
            )
            // 激活段：从轨道起点到圆钮
            drawRoundRect(
                color = accent,
                topLeft = Offset(startX, y - trackHeightPx / 2f),
                size = Size((knobX - startX).coerceAtLeast(0f), trackHeightPx),
                cornerRadius = CornerRadius(trackHeightPx / 2f),
            )
            // 圆钮（实心）
            drawCircle(color = accent, radius = r, center = Offset(knobX, y))
        }
    }
}

/** 圆钮半径。 */
private val KNOB_RADIUS: Dp = 10.dp

/** 轨道粗细。 */
private val TRACK_HEIGHT: Dp = 4.dp

/**
 * 判定拖动方向要攒够的位移（px）。
 *
 * 小于这个值看不出是横着走还是竖着走，先攒着。
 */
private const val TOUCH_SLOP = 12f

/**
 * 值 → 轨道上的比例（0..1）。
 *
 * 轨道和圆钮都用它 —— 两者天生对齐。
 */
internal fun sliderFraction(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
): Float {
    val span = range.endInclusive - range.start
    if (span <= 0f) return 0f
    return ((value - range.start) / span).coerceIn(0f, 1f)
}

/**
 * 吸附到最近的档位。
 *
 * @param steps 档位之间的**段数**（0 = 连续）。
 *   比如 40–400、每档 10 Hz，就是 36 段 —— 传 35（M3 的 `steps` 语义：
 *   它说的是「中间隔了几段」，总档位数 = steps + 2）。
 */
internal fun sliderSnap(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
): Float {
    val clamped = value.coerceIn(range.start, range.endInclusive)
    if (steps <= 0) return clamped
    val span = range.endInclusive - range.start
    if (span <= 0f) return range.start
    val step = span / (steps + 1)
    val index = ((clamped - range.start) / step).roundToInt().coerceIn(0, steps + 1)
    return range.start + index * step
}

/**
 * 轨道上的横坐标（px）→ 值。
 *
 * 轨道的两端留出半个圆钮的宽度 —— 圆钮最左时整颗都在轨道里，
 * 最右时也一样。
 */
internal fun sliderValueFromX(
    x: Float,
    widthPx: Float,
    knobRadiusPx: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
): Float {
    val start = knobRadiusPx
    val end = widthPx - knobRadiusPx
    if (end <= start) return range.start
    val fraction = ((x - start) / (end - start)).coerceIn(0f, 1f)
    val raw = range.start + fraction * (range.endInclusive - range.start)
    return sliderSnap(raw, range, steps)
}
