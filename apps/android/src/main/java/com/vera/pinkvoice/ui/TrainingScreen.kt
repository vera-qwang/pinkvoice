package com.vera.pinkvoice.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.VoiceEngine

/**
 * F1/F2 页的内容：共振峰分析结果。
 *
 * F0 页回答「我现在多高」，这一页回答「我的**共振峰**是多少、稳不稳」。
 *
 * ## 只显示分析结果，不做评判
 *
 * 这一页**只显示测出来的共振峰**，不显示任何「目标」：
 *
 * - 没有目标区
 * - 没有「离目标还差多少」
 * - 没有「保持 N 秒算达标」
 * - 没有元音身份判定
 *
 * 原因：目标区那套东西的数值是**我们自己定的**（人口平均值 × 男女比值），
 * 既不是用户的需求，也不能保证可达 —— 用户的元音空间本来就偏离人口平均。
 * 显示一个够不到的目标，只会让界面一直在说「没达标」。
 *
 * 分析口径本身是可靠的 —— 和参照工具逐帧对照，
 * 中位误差 F1 1.4 Hz、F2 2.3 Hz（见 `docs/vowel-training.md` §13）。
 *
 * ## 界面刻意不加解释文字
 *
 * 这一页只留三样东西：**频谱图**、**三个读数**、**测量状态**。
 *
 * 之前还有「开口度」「舌位前后」这类说明和两个标题，
 * 全是给懂行的人看的 —— 但看图的人本来就知道 F1/F2 是什么，
 * 不懂的也不会因为多一行字就懂。去掉之后，频谱图能占满卡片，
 * 读数也能做得更大。
 *
 * 头部、控制条、导航栏由根页面 [PinkVoiceApp] 统一管。
 */
@Composable
fun FormantContent(
    engine: VoiceEngine,
    /** 显示窗口（秒）—— 跟「回放窗口」设置走。 */
    windowSeconds: Int = AnalysisTiming.DEFAULT_DISPLAY_SECONDS,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current
    val quality by engine.qualityState.collectAsState()
    val status by engine.status.collectAsState()
    val running = status is com.vera.pinkvoice.audio.EngineStatus.Running

    // 只在训练页打开时才跑 LPC（监测页不需要）。
    //
    // 用 DisposableEffect 而不是 LaunchedEffect：
    // LaunchedEffect 只管"进来"，**离开时不会关**——
    // 用户进过一次 F1/F2 页再回 F0 页，LPC 就一直在跑（白烧 CPU）。
    // 引擎那边的注释也写了「默认不跑，训练页打开时才启用」，
    // 所以离开这一页就得把开关关回去。
    //
    // 引擎的 setter 收到 false 会把分析器置空、状态清空，
    // 频谱图的历史也就自然清掉了 —— 重新进来时是新的历史，
    // SpectrogramView 用 remember(history, ...) 作 key，
    // 会重建一个新的滚动缓冲并从历史重建一次，不会崩、也不会串帧。
    DisposableEffect(engine) {
        engine.qualityAnalysisEnabled = true
        onDispose {
            engine.qualityAnalysisEnabled = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            // 和 F0 页一样：头 → 第一张卡 12 dp，卡片 → 控制条 12 dp。
            .padding(top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ---------------- 频谱 + 读数 ----------------
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
        ) {
            Column(Modifier.padding(10.dp)) {
                SpectrogramView(
                    history = engine.spectrogramHistory,
                    active = running,
                    windowSeconds = windowSeconds,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
                Spacer(Modifier.height(10.dp))

                // ---- 读数 ----
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FormantReadout(
                        label = "F1",
                        value = quality.formants.f1,
                        active = quality.valid,
                        modifier = Modifier.weight(1f),
                    )
                    FormantReadout(
                        label = "F2",
                        value = quality.formants.f2,
                        active = quality.valid,
                        modifier = Modifier.weight(1f),
                    )
                    FormantReadout(
                        label = "F3",
                        value = quality.formants.f3,
                        active = quality.valid,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * 一个共振峰的读数。
 */
@Composable
private fun FormantReadout(
    label: String,
    value: Float,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val has = active && value > 0f
    Column(modifier = modifier) {
        Text(
            text = label,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = if (has) "${value.toInt()} Hz" else "—",
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (has) {
                MaterialTheme.colorScheme.onBackground
            } else {
                MaterialTheme.colorScheme.outline
            },
        )
    }
}
