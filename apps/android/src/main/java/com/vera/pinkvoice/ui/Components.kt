package com.vera.pinkvoice.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.vera.pinkvoice.audio.PitchMath

/**
 * 状态点：一个小圆点。
 *
 * **颜色由调用方传入** —— 组件本身不决定"运行中绿 / 空闲灰"这类状态色，
 * 那样会把语义写死在一个通用组件里。
 *
 * 当前唯一的调用点是控制条的「开始监听」按钮，固定传 `Color.White`。
 */
@Composable
fun StatusDot(color: Color, size: androidx.compose.ui.unit.Dp = 10.dp) {
    Canvas(Modifier.size(size)) {
        drawCircle(color)
        // 中心再叠一个更小的白点（半径 = size / 2.4），做柔光效果。
        drawCircle(Color.White.copy(alpha = 0.35f), radius = this.size.minDimension / 2.4f)
    }
}

/**
 * 音分指针表。
 *
 * 中心 0 cent 为"准"，±10 cent 为绿色区（唱准了），越偏越红。
 * 对唱歌来说这是比数字更有用的反馈形式——一眼看出偏高还是偏低。
 */
@Composable
fun CentsGauge(
    cents: Float,
    voiced: Boolean,
    textMeasurer: TextMeasurer,
    modifier: Modifier = Modifier,
    rangeCents: Float = 50f,
) {
    val palette = LocalVoicePalette.current

    // 刻度文字的测量结果缓存起来。内容（"-50" / "0" / "+50"）和字号都不变，
    // 每帧重新 measure 是浪费——读数 30 Hz 更新，就是每秒 90 次测量。
    val labelStyle = remember(palette.axisLabel) {
        TextStyle(fontSize = 10.sp, color = palette.axisLabel)
    }
    val leftText = remember(rangeCents) { "-${rangeCents.toInt()}" }
    val rightText = remember(rangeCents) { "+${rangeCents.toInt()}" }
    val rightSize = remember(textMeasurer, rightText, labelStyle) {
        textMeasurer.measure(rightText, labelStyle).size
    }
    val zeroSize = remember(textMeasurer, labelStyle) {
        textMeasurer.measure("0", labelStyle).size
    }

    Canvas(modifier.height(34.dp)) {
        val w = size.width
        val h = size.height
        val axisY = h * 0.42f
        val halfRange = w / 2f

        // 轨道
        drawRoundRect(
            color = palette.meterTrack,
            topLeft = Offset(0f, axisY - 3f),
            size = Size(w, 6f),
            cornerRadius = CornerRadius(3f),
        )
        // 唱准区 ±10 cent
        val inTuneWidth = 10f / rangeCents * halfRange
        drawRoundRect(
            color = palette.inTune.copy(alpha = 0.5f),
            topLeft = Offset(halfRange - inTuneWidth, axisY - 3f),
            size = Size(inTuneWidth * 2, 6f),
            cornerRadius = CornerRadius(3f),
        )
        // 中心刻度
        drawLine(
            color = palette.axisLabel,
            start = Offset(halfRange, axisY - 9f),
            end = Offset(halfRange, axisY + 9f),
            strokeWidth = 1.5f,
        )

        // 指针
        if (voiced) {
            val clamped = cents.coerceIn(-rangeCents, rangeCents)
            val x = halfRange + clamped / rangeCents * halfRange
            val color = when {
                abs(cents) <= 10f -> palette.inTune
                abs(cents) <= 25f -> palette.nearTune
                else -> palette.offTune
            }
            drawLine(
                color = color.copy(alpha = 0.35f),
                start = Offset(x, axisY - 16f),
                end = Offset(x, axisY + 16f),
                strokeWidth = 7f,
            )
            drawCircle(color, radius = 7f, center = Offset(x, axisY))
            drawCircle(palette.needleInner, radius = 2.6f, center = Offset(x, axisY))
        }

        // 刻度文字（测量结果已缓存；定位避免右侧 "+50" 被裁掉）
        drawText(textMeasurer, leftText, Offset(0f, axisY + 13f), labelStyle)
        drawText(textMeasurer, "0", Offset(halfRange - zeroSize.width / 2f, axisY + 13f), labelStyle)
        drawText(
            textMeasurer,
            rightText,
            Offset(w - rightSize.width, axisY + 13f),
            labelStyle,
        )
    }
}

/** 竖直电平表：麦克风输入强度（0..1 归一化后传入）。 */
@Composable
fun LevelMeter(
    level: Float,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current
    Canvas(modifier.width(8.dp).height(56.dp)) {
        val w = size.width
        val h = size.height
        drawRoundRect(
            color = palette.meterTrack,
            topLeft = Offset(0f, 0f),
            size = Size(w, h),
            cornerRadius = CornerRadius(w / 2),
        )
        val ratio = level.coerceIn(0f, 1f)
        if (ratio > 0f) {
            val fillH = h * ratio
            drawRoundRect(
                color = palette.meterFill,
                topLeft = Offset(0f, h - fillH),
                size = Size(w, fillH),
                cornerRadius = CornerRadius(w / 2),
            )
        }
    }
}

/** 停止/录音的小方块图标。 */
@Composable
fun StopGlyph(modifier: Modifier = Modifier, color: Color = Color.White) {
    Canvas(modifier.size(14.dp)) {
        drawRoundRect(
            color = color,
            topLeft = Offset(size.width * 0.18f, size.height * 0.18f),
            size = Size(size.width * 0.64f, size.height * 0.64f),
            cornerRadius = CornerRadius(3f),
        )
    }
}

/** 分区标题。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    androidx.compose.material3.Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** 键值详情行。 */
@Composable
fun DetailRow(label: String, value: String, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.Text(
            text = label,
            fontSize = 13.sp,
            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        androidx.compose.material3.Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 频率范围指示器。
 *
 * 显示当前可见的频率范围，点一下回到默认。
 * 范围不是默认的时候前面加个 ↺，提示"点它可以复位"。
 *
 * 频率后面跟对应的音名（「98–332 Hz (G2–E4)」）；低端 / 高端各按
 * 自己所在的音域上色（和读数卡的「音域」、绘图区的色带同一套颜色）。
 */
@Composable
fun FrequencyRangeChip(
    range: FrequencyRange,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current
    // 只读这一个 composable 里的状态，滑动时不会牵连整屏重组
    val min = range.min
    val max = range.max
    val changed = !range.isDefault
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val loColor = bandColorOf(min, palette)
    val hiColor = bandColorOf(max, palette)
    val label = buildAnnotatedString {
        withStyle(SpanStyle(color = loColor)) { append("${min.roundToInt()}") }
        withStyle(SpanStyle(color = secondary)) { append("–") }
        withStyle(SpanStyle(color = hiColor)) { append("${max.roundToInt()}") }
        withStyle(SpanStyle(color = secondary)) { append(" Hz (") }
        withStyle(SpanStyle(color = loColor)) { append(PitchMath.hzToNoteName(min.toDouble())) }
        withStyle(SpanStyle(color = secondary)) { append("–") }
        withStyle(SpanStyle(color = hiColor)) { append(PitchMath.hzToNoteName(max.toDouble())) }
        withStyle(SpanStyle(color = secondary)) { append(")") }
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = changed) { range.reset() }
            // 左侧**不垫**：↺ 的左缘要和绘图区左缘对齐（外面 Row 的
            // start = 36 已经对上了）。右侧留 6 dp 做点击余量。
            .padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (changed) {
            // 用 Material 图标而不是文字字形 ⟲：那个字会回退到符号字体，
            // 只有数字的一半高（真机看就是个小点）。11 dp 的 Refresh 图标
            // 墨迹高 ~7 dp，和 11 sp 的数字（真机实测墨迹 25 px @3.5x ≈ 7.1 dp）一样大。
            // 图标自带的视口留白（左侧约 2 dp）用负偏移抵掉：↺ 的墨迹
            // 左缘才和绘图区左缘对齐（和 iOS 一样）。
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = null,
                tint = palette.primaryInk,
                modifier = Modifier
                    .offset(x = (-2).dp)
                    .size(11.dp),
            )
        }
        Text(
            text = label,
            fontSize = 11.sp,
            // 行高显式钉住：不写会继承 MaterialTheme 的 24 sp，
            // 把底部信息条撑高一大截（和 iOS 修过的是同一个问题）。
            lineHeight = 14.sp,
            fontWeight = if (changed) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
    }
}
