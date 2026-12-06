package com.vera.pinkvoice.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

/**
 * 手画的麦克风图标。
 *
 * ## 为什么不用 material-icons 的 `Icons.Default.Mic`
 *
 * 项目只依赖 `material-icons-core`，它只有二十来个基础图标，
 * `Mic` / `Stop` 都不在里面（见 `Components.kt` 里同款的自绘图形）。
 * 而 `material-icons-extended` 是几 MB 的依赖 ——
 * 这个项目明确不引入新的运行时依赖（见 CONTRIBUTING.md）。
 *
 * 所以自己画：几行 `Canvas`，没有依赖，尺寸也能跟着缩放。
 */
@Composable
fun MicGlyph(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.36f, h * 0.10f),
            size = Size(w * 0.28f, h * 0.46f),
            cornerRadius = CornerRadius(w * 0.14f),
            style = Stroke(width = 2.dp.toPx()),
        )
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.22f, h * 0.18f),
            size = Size(w * 0.56f, h * 0.60f),
            style = Stroke(width = 2.dp.toPx()),
        )
        drawLine(
            color = tint,
            start = Offset(cx, h * 0.78f),
            end = Offset(cx, h * 0.92f),
            strokeWidth = 2.dp.toPx(),
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.34f, h * 0.92f),
            end = Offset(w * 0.66f, h * 0.92f),
            strokeWidth = 2.dp.toPx(),
        )
    }
}
