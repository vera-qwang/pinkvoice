package com.vera.pinkvoice.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.R
import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.AudioOutputInfo
import com.vera.pinkvoice.audio.VoiceEngine
import kotlin.math.roundToInt

/**
 * 设置面板。
 *
 * 分三层，一层只放一类东西：
 *
 * 1. **设置** —— 用户真的会改的：外观 / 返听 / 回放
 * 2. **高级** —— 默认折叠：操作说明 + 诊断值（不是每次都要看的东西）
 * 3. **承诺** —— 隐私说明，固定在最后
 *
 * 之前是一个平铺的长列表：设置项、使用说明、诊断值混在一起，
 * 一屏放不下；而且没有滚动容器，小屏或大字体下直接被裁掉。
 *
 * 另一个毛病是**禁用原因离得太远**：返听音量滑块在没接耳机时是灰的，
 * 但「为什么灰、怎么才能用上」写在面板最底部，隔了七八行。
 * 现在这个原因就贴在滑块下面。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(
    onDismiss: () -> Unit,
    engine: VoiceEngine,
    device: AudioOutputInfo.Device,
    monitoringAvailable: Boolean,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    noiseLevel: Float,
    onNoiseLevelChange: (Float) -> Unit,
    voiceEnhance: Float,
    onVoiceEnhanceChange: (Float) -> Unit,
    replayWindow: Int,
    onReplayWindowChange: (Int) -> Unit,
    gain: Float,
    onGainChange: (Float) -> Unit,
    /**
     * 当前可见的频率范围。
     *
     * 由根页面 [PinkVoiceApp] 创建并传下来——高级区里的「恢复默认」
     * 要复位的是**同一个对象**，否则复位的不是屏幕上那条曲线。
     */
    range: FrequencyRange,
    /**
     * 额外的分组（AI 版放「AI 对话」进来）。
     *
     * 设置面板在 `src/main`，不能直接引用 `src/ai` 里的东西 ——
     * 所以给一个 flavor 无关的插槽。主版不传，AI 版传一个入口。
     */
    extraContent: @Composable () -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // 只有设置面板打开时才订阅延迟明细——面板是折叠的，不该让主界面为它重组
    val latency by engine.latency.collectAsState()
    val dropped by engine.droppedBytes.collectAsState()
    val autoOffsetMs by engine.autoOffsetMs.collectAsState()

    // 高级区默认折叠。
    //
    // 里面的东西是"诊断值 + 操作说明"，不是每次打开都要看；
    // 默认展开会让面板超出一屏，用户每次都得先滚一遍才能碰到设置。
    // 记住展开状态——用户翻到高级区看了一次，下次进来还是展开的。
    var advancedOpen by rememberSaveable { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // ModalBottomSheet 的内容**默认不滚动**，超出部分会被直接裁掉。
                // 这里限一个最大高度（比屏幕矮），下面用滚动容器消化多出来的内容，
                // 小屏和大字体下就不会有内容被裁。
                .heightIn(max = maxSheetHeight())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            // 标题固定在上方，不跟着内容一起滚走。
            Text(
                text = "设置",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Spacer(Modifier.height(2.dp))

                // ---------------- AI 版专属分组 ----------------
                //
                // 放最上面 —— 一打开设置就能看到，不用往下滚。
                extraContent()

                // ---------------- 外观 ----------------
                GroupLabel("外观")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    ThemeMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = themeMode == mode,
                            onClick = { onThemeModeChange(mode) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = ThemeMode.entries.size,
                            ),
                            colors = SegmentedButtonDefaults.colors(
                                activeContainerColor = MaterialTheme.colorScheme.primary,
                                activeContentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            Text(mode.displayName)
                        }
                    }
                }

                // ---------------- 返听 ----------------
                //
                // 音量滑块和降噪滑块归成一组：它们管的是同一件事——
                // "耳朵里听到的声音长什么样"。
                GroupLabel("返听")

                SectionLabel("返听音量")
                LabeledSlider(
                    value = gain,
                    // 返听不可用时滑块置灰不可拖——避免让人以为调了音量有效果
                    onValueChange = { if (monitoringAvailable) onGainChange(it) },
                    enabled = monitoringAvailable,
                    valueText = if (monitoringAvailable) {
                        "${(gain * 100).roundToInt()}%"
                    } else {
                        "不可用"
                    },
                    // 0%–200%。超过 100% 走软件增益（硬件音量封顶 1.0）。
                    valueRange = 0f..2f,
                )
                // **状态行紧贴在滑块下面**——
                // 滑块为什么是灰的、怎么才能用上，必须在看得见的地方说清楚。
                MonitoringStatusLine(
                    monitoringAvailable = monitoringAvailable,
                    device = device,
                )

                SectionLabel("降噪")
                LabeledSlider(
                    value = noiseLevel,
                    onValueChange = onNoiseLevelChange,
                    enabled = true,
                    valueText = if (noiseLevel <= 0f) {
                        "关闭"
                    } else {
                        "${noiseGateThresholdDb(noiseLevel).roundToInt()} dB"
                    },
                )
                Text(
                    text = "降噪只影响耳朵里听到的声音，曲线和读数仍是真实声音。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                SectionLabel("人声增强")
                LabeledSlider(
                    value = voiceEnhance,
                    onValueChange = onVoiceEnhanceChange,
                    enabled = true,
                    valueText = if (voiceEnhance <= 0f) {
                        "关闭"
                    } else {
                        "${(voiceEnhance * 100).roundToInt()}%"
                    },
                )
                Text(
                    text = "把人声自动提到舒服的音量，再补一点清晰度。" +
                        "关掉就是原来的声音。同样只影响耳朵，曲线和读数不变。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // ---------------- 回放 ----------------
                GroupLabel("回放")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    REPLAY_WINDOW_OPTIONS.forEachIndexed { index, seconds ->
                        SegmentedButton(
                            selected = replayWindow == seconds,
                            onClick = { onReplayWindowChange(seconds) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = REPLAY_WINDOW_OPTIONS.size,
                            ),
                            colors = SegmentedButtonDefaults.colors(
                                activeContainerColor = MaterialTheme.colorScheme.primary,
                                activeContentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            Text("${seconds}秒")
                        }
                    }
                }
                Text(
                    text = "只回放最近这一段，音频只在内存里，不落盘不上传。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // ---------------- 高级（默认折叠） ----------------
                Spacer(Modifier.height(2.dp))
                AdvancedHeader(expanded = advancedOpen, onToggle = { advancedOpen = !advancedOpen })
                AnimatedVisibility(
                    visible = advancedOpen,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionLabel("频率范围")
                        Text(
                            text = "曲线上有两条参考线：「虚线」= 窗口平均音高，" +
                                "「实线 + 圆点」= 当前音高。颜色跟着所在音域走（女声区粉、男声区蓝）。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "在曲线上「上下滑动」可以调整可见的频率范围，" +
                                "「双指捏合」可以缩放。默认覆盖 80–270 Hz，" +
                                "也就是男声区和女声区。改过的范围点一下右下角就能复位。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // 频率范围是可以改的，所以这里给一个显眼的复位入口——
                        // 之前只有一句"点右下角就能复位"，很多人根本不知道有这回事。
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "当前 ${range.min.roundToInt()}–${range.max.roundToInt()} Hz",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.weight(1f))
                            OutlinedButton(
                                onClick = { range.reset() },
                                // 已经是默认值时没什么可复位——置灰比点了没反应清楚。
                                enabled = !range.isDefault,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(
                                    text = "恢复默认 " +
                                        "${range.defaultMin.roundToInt()}–${range.defaultMax.roundToInt()} Hz",
                                    fontSize = 13.sp,
                                )
                            }
                        }

                        SectionLabel("视觉对齐")
                        Text(
                            text = "曲线会自动补偿输出延迟，让它和耳朵听到的同步。" +
                                "蓝牙耳机这段延迟系统测得到（实测约 390 ms），已自动计入。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "当前对齐 ${autoOffsetMs.roundToInt()} ms（输出延迟 − 分析延迟）",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        SectionLabel("延迟明细")
                        DetailRow("采集（麦克风 → App）", "${latency.inputMs.roundToInt()} ms")
                        DetailRow("输出（App → 扬声器）", "${latency.outputMs.roundToInt()} ms")
                        DetailRow("分析（FIR + YIN）", "${latency.analysisMs.roundToInt()} ms")
                        DetailRow("当前输出设备", device.name)
                        DetailRow("返听丢样", "${dropped / 2} 帧")
                    }
                }

                Spacer(Modifier.height(2.dp))

                // ---------------- 隐私承诺 ----------------
                Text(
                    text = androidx.compose.ui.res.stringResource(R.string.privacy_footnote),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 分组标题。
 *
 * 比 [SectionLabel] 大一号——面板里有两层结构（组 / 组内的项），
 * 全用同一个字号就分不清哪条是组、哪条是项。
 */
@Composable
private fun GroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    )
}

/**
 * 高级区的标题行（整行可点）。
 *
 * 展开/收起的指示用 Unicode 符号——项目里没有 material-icons-extended，
 * 为了一个箭头去加一个依赖不值得。项目里已有的 ⟲ / ▶ / ■ 也是这个路子。
 */
@Composable
private fun AdvancedHeader(
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                // 无障碍：告诉读屏软件这个点击是干什么的
                onClickLabel = if (expanded) "收起高级设置" else "展开高级设置",
                onClick = onToggle,
            )
            // 整行都是点击区，高度给到 48 dp（无障碍最小点击区）
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GroupLabel("高级")
        Spacer(Modifier.weight(1f))
        Text(
            text = if (expanded) "收起" else "展开",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = if (expanded) "⌄" else "›",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 返听状态行 —— **紧贴在返听音量滑块下面**。
 *
 * 之前这段话写在面板最底部，离滑块隔了七八行：
 * 用户只看到一个灰掉的滑块和「不可用」两个字，
 * 既不知道为什么不可用，也不知道怎么才能用上。
 */
@Composable
private fun MonitoringStatusLine(
    monitoringAvailable: Boolean,
    device: AudioOutputInfo.Device,
) {
    if (monitoringAvailable) {
        Text(
            text = "返听可用：当前输出到${device.kind.deviceLabel()}。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(16.dp)
                .padding(top = 2.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "未接耳机：手机扬声器会啸叫，已自动关闭返听。" +
                "接上耳机或蓝牙耳机后自动恢复。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 输出设备的中文名，给"返听是否可用"的说明用。 */
private fun AudioOutputInfo.Kind.deviceLabel(): String = when (this) {
    AudioOutputInfo.Kind.BLUETOOTH -> "蓝牙耳机"
    AudioOutputInfo.Kind.WIRED -> "有线耳机"
    AudioOutputInfo.Kind.SPEAKER -> "手机扬声器"
    AudioOutputInfo.Kind.OTHER -> "外接音频设备"
}

/**
 * 面板内容的最大高度。
 *
 * 比屏幕矮一截：给顶部留出状态栏/手势条的位置。
 * 内容超过这个高度就靠滚动消化，不会被裁掉。
 */
@Composable
private fun maxSheetHeight(): Dp {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    return (screenHeightDp - 72).coerceAtLeast(240).dp
}

/**
 * 一条带数值标签的滑块。
 *
 * 两个滑块（返听音量 / 降噪）共用，所以：
 * - 长度一样（数值列定宽，两条对齐）
 * - 样式一样（小圆点拇指，不是 M3 那个竖条）
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun LabeledSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    enabled: Boolean,
    valueText: String,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
) {
    val primary = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = primary,
                activeTrackColor = primary,
                inactiveTrackColor = track,
                disabledThumbColor = MaterialTheme.colorScheme.outline,
                disabledActiveTrackColor = MaterialTheme.colorScheme.outline,
                disabledInactiveTrackColor = track,
            ),
            // M3 默认的拇指是一条竖线，又高又抢眼——换成小圆点。
            thumb = {
                Box(
                    Modifier
                        .size(16.dp)
                        .background(
                            if (enabled) primary else MaterialTheme.colorScheme.outline,
                            CircleShape,
                        ),
                )
            },
            // 默认轨道在拇指两侧各留一段缺口，这里要连续的。
            track = { state ->
                SliderDefaults.Track(
                    sliderState = state,
                    colors = SliderDefaults.colors(
                        thumbColor = primary,
                        activeTrackColor = primary,
                        inactiveTrackColor = track,
                        disabledThumbColor = MaterialTheme.colorScheme.outline,
                        disabledActiveTrackColor = MaterialTheme.colorScheme.outline,
                        disabledInactiveTrackColor = track,
                    ),
                    drawStopIndicator = null,
                    drawTick = { _, _ -> },
                )
            },
            modifier = Modifier.weight(1f),
        )
        Text(
            text = valueText,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // 定宽：两条滑块才能一样长
            modifier = Modifier.width(48.dp),
            textAlign = TextAlign.End,
        )
    }
}

/**
 * 回放窗口的档位（秒）。
 *
 * 和图形显示区间用的是同一组数字（[AnalysisTiming.WINDOW_OPTIONS]）——
 * 图形上看到的，就是回放会播出来的。
 */
private val REPLAY_WINDOW_OPTIONS = AnalysisTiming.WINDOW_OPTIONS
