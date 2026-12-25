package com.vera.pinkvoice.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.BuildConfig
import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.VoiceEngine
import kotlin.math.roundToInt

/**
 * 设置面板。
 *
 * ## 分组
 *
 * 内容**对着 iOS 的设置页**来（`apps/ios/.../UI/SettingsSheet.swift`）：
 *
 * 1. **外观** —— 主题三档
 * 2. **返听** —— 音量（+ Android 才有的降噪 / 人声增强）
 * 3. **频率范围** —— 下限 / 上限两个滑块
 * 4. **回放** —— 窗口档位
 * 5. **AI 对话** —— 只有 AI 版有，点进去是设置面板里的一个子页
 * 6. **诊断** —— 只读诊断值，默认折叠
 *
 * 以前是一个平铺的长列表：设置项、使用说明、诊断值混在一起，一屏放不下；
 * 而且没有滚动容器，小屏或大字体下直接被裁掉。
 *
 * ## 为什么没有大段说明文字
 *
 * iOS 那边**一句说明都没有** —— 每个控件自己说清楚自己是什么，
 * 说明文字只留在真正需要解释的地方（比如「频率范围」下面那句手势提示）。
 *
 * 以前 Android 这边到处是「降噪只影响耳朵里听到的声音，曲线和读数仍是真实声音。」
 *这类说明，一屏里有一半是字，控件反而被挤到看不见。照 iOS 收一收。
 *
 * ## 跟 iOS 的两处差别（有意为之）
 *
 * | | iOS | Android |
 * |---|---|---|
 * | 降噪 / 人声增强 | 没有（系统 `.voiceChat` 已经做了，再做一遍会叠加失真） | 有（Android 的采集链路没有系统降噪） |
 * | 隐私脚注 | 没有 | 也没有（承诺放在 README 和 `docs/privacy.md` 里） |
 *
 * 别的都一样了：**没有诊断区**（iOS 先删的，Android 后跟上 ——
 * 对齐是自动生效的，延迟明细对用户没用），**返听音量没接耳机也能调**
 * （用户要的是「等会儿接上耳机用什么音量」）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(
    onDismiss: () -> Unit,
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
     * 采集模式（见 [VoiceEngine.CaptureMode]）。
     *
     * 换模式要重启录音器，所以由根页面负责重启，
     * 面板这边只负责显示和上报。
     */
    captureMode: VoiceEngine.CaptureMode,
    onCaptureModeChange: (VoiceEngine.CaptureMode) -> Unit,
    /**
     * 当前可见的频率范围。
     *
     * 由根页面 [PinkVoiceApp] 创建并传下来——频率范围那一节里的「恢复默认」
     * 要复位的是**同一个对象**，否则复位的不是屏幕上那条曲线。
     */
    range: FrequencyRange,
    /**
     * AI 版才有对话设置（主版是 null）。
     *
     * 设置面板在 `src/main`，不能直接引用 `src/ai` 里的东西 ——
     * 所以走 flavor 无关的 [AiEntry] 抽象：主版传 null，AI 版传一个入口。
     */
    aiEntry: AiEntry? = null,
    /**
     * AI 那一组是否展开。
     *
     * **由根页面持有**（不是面板自己）——
     * 状态存在面板里的话，面板一关就没了（`rememberSaveable` 只在
     * Activity 重建时恢复），用户每次打开设置都要重新点开一次。
     */
    aiExpanded: Boolean = false,
    onAiExpandedChange: (Boolean) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        // 设置面板里的一切都是**品牌粉**。
        //
        // 主界面（开始监听按钮、底部导航）还是品牌蓝 —— 两边不一样是有意的：
        // 设置是「另一个世界」，用粉色不会让人以为主界面也变了。
        //
        // 换法是给这一块**套一个改过配色的 MaterialTheme**，
        // 而不是一个个控件去传颜色 —— 按钮、文本按钮、
        // 分段控件就都跟着变了。
        //
        // primary 取**描边档**的品牌粉（`palette.trace`）：
        // 它是填充的图形元素（滑块、描边），白底上 3.76:1，达图形元素要的 3:1；
        // 品牌浅粉（1.88:1）只适合当**容器底色**配深墨蓝字，
        // 那是 `secondary` / `onSecondary` 的活。
        val palette = LocalVoicePalette.current
        val scheme = MaterialTheme.colorScheme
        val settingsScheme = scheme.copy(
            primary = palette.trace,
            onPrimary = InkOnBrand,
        )

        MaterialTheme(colorScheme = settingsScheme) {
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
                    // 行距 6 dp —— 以前 10 dp，一屏放不下几条就得滚。
                    // 分组之间靠 [GroupLabel] 自己的上边距拉开（12 dp），
                    // 组内就贴着走。
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Spacer(Modifier.height(2.dp))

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
                                    // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                                    // 描边档的粉只有 3.9:1，当底色字看不清。
                                    activeContainerColor = MaterialTheme.colorScheme.secondary,
                                    activeContentColor = MaterialTheme.colorScheme.onSecondary,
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

                    LabeledSlider(
                        value = gain,
                        label = "返听音量",
                        // **没接耳机也能调**。
                        //
                        // 以前这里是灰的、还配一句「未接耳机…已自动关闭返听」——
                        // 但用户要的就是「等会儿接上耳机用什么音量」，
                        // 不让他现在定好，等插上耳机还得回来改一遍。
                        //
                        // 没接耳机时**引擎那边**不返听（扬声器会啸叫），
                        // 那是采集/播放的事，不是这里该拦的。
                        onValueChange = onGainChange,
                        enabled = true,
                        valueText = "${(gain * 100).roundToInt()}%",
                        // 0%–200%。超过 100% 走软件增益（硬件音量封顶 1.0）。
                        valueRange = 0f..2f,
                    )

                    LabeledSlider(
                        value = noiseLevel,
                        label = "降噪",
                        onValueChange = onNoiseLevelChange,
                        enabled = true,
                        valueText = if (noiseLevel <= 0f) {
                            "关闭"
                        } else {
                            "${noiseGateThresholdDb(noiseLevel).roundToInt()} dB"
                        },
                    )

                    LabeledSlider(
                        value = voiceEnhance,
                        label = "人声增强",
                        onValueChange = onVoiceEnhanceChange,
                        enabled = true,
                        valueText = if (voiceEnhance <= 0f) {
                            "关闭"
                        } else {
                            "${(voiceEnhance * 100).roundToInt()}%"
                        },
                    )

                    // ---------------- 采集 ----------------
                    //
                    // 「录进来的信号要不要先让系统处理一遍」。
                    //
                    // 这一组决定的是**信号本身**，和上面的返听组不一样：
                    // 返听只管耳朵里听到什么，采集管的是**曲线和读数**。
                    //
                    // iOS 那边走的是系统语音处理（`.voiceChat`），
                    // Android 对应的是 `VOICE_COMMUNICATION` ——
                    // 但**不能照搬**：它的回声消除会把手机扬声器自己的声音
                    // 从麦克风里消掉（实测整段低 26 dB），
                    // 返听和回放就哑了。所以只提供「原始 / 系统降噪」两档。
                    //
                    // 真机实测的完整结论见 `docs/capture-modes.md`。
                    GroupLabel("采集")
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        VoiceEngine.CaptureMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = captureMode == mode,
                                onClick = { onCaptureModeChange(mode) },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = VoiceEngine.CaptureMode.entries.size,
                                ),
                                colors = SegmentedButtonDefaults.colors(
                                    // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                                    // 描边档的粉只有 3.9:1，当底色字看不清。
                                    activeContainerColor = MaterialTheme.colorScheme.secondary,
                                    activeContentColor = MaterialTheme.colorScheme.onSecondary,
                                ),
                            ) {
                                Text(mode.label, fontSize = 12.sp)
                            }
                        }
                    }
                    Text(
                        text = captureMode.note,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // ---------------- 频率范围 ----------------
                    //
                    // 以前这一节藏在「高级」里折叠着，没人找得到 ——
                    // iOS 把它放在一级，跟着做。
                    GroupLabel("频率范围")
                    LabeledSlider(
                        value = range.min.coerceIn(MIN_SLIDER_HZ, MAX_MIN_SLIDER_HZ),
                        label = "下限",
                        // **两个滑块互斥**：下限不能超过上限 − 20 Hz。
                        // 之前各自独立，能拖成「400–100 Hz」倒置并持久化，
                        // 界面显示 400–100、曲线却按 100–400 画。
                        onValueChange = {
                            range.setRange(minOf(it, range.max - FrequencyRange.MIN_GAP_HZ), range.max)
                        },
                        enabled = true,
                        valueText = "${range.min.roundToInt()} Hz",
                        valueRange = MIN_SLIDER_HZ..MAX_MIN_SLIDER_HZ,
                        steps = MIN_SLIDER_STEPS,
                    )
                    LabeledSlider(
                        value = range.max.coerceIn(MIN_MAX_SLIDER_HZ, MAX_SLIDER_HZ),
                        label = "上限",
                        onValueChange = {
                            range.setRange(range.min, maxOf(it, range.min + FrequencyRange.MIN_GAP_HZ))
                        },
                        enabled = true,
                        valueText = "${range.max.roundToInt()} Hz",
                        valueRange = MIN_MAX_SLIDER_HZ..MAX_SLIDER_HZ,
                        steps = MAX_SLIDER_STEPS,
                    )
                    // 曲线上也能拖 —— 说一句在哪儿拖。
                    //
                    // 和「恢复默认」**同一行**，而且「恢复默认」只是个文字按钮
                    // （不是带边框的大按钮）—— 这一行原来占了两行，
                    // 又是说明又是按钮，白占一屏。
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "也可以在曲线上上下拖动来平移。",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        // 频率范围是可以改的，所以这里给一个复位入口——
                        // 之前只有一句"点右下角就能复位"，很多人根本不知道有这回事。
                        TextButton(
                            onClick = { range.reset() },
                            // 已经是默认值时没什么可复位——置灰比点了没反应清楚。
                            enabled = !range.isDefault,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 8.dp,
                            ),
                            modifier = Modifier.heightIn(min = 36.dp),
                        ) {
                            Text(text = "恢复默认", fontSize = 13.sp)
                        }
                    }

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
                                    // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                                    // 描边档的粉只有 3.9:1，当底色字看不清。
                                    activeContainerColor = MaterialTheme.colorScheme.secondary,
                                    activeContentColor = MaterialTheme.colorScheme.onSecondary,
                                ),
                            ) {
                                Text("${seconds}秒")
                            }
                        }
                    }

                    // ---------------- 版本 ----------------
                    //
                    // 显示**构建号**（versionCode），不只显示版本名。
                    //
                    // 同一条版本号下可能重发过好几次 ——
                    // 光看「1.1.0」分不清装的是哪一版（构建号每次构建都不一样）。
                    // 报 bug 时这一行就是「你装的是哪一版」的唯一凭据。
                    GroupLabel("版本")
                    Text(
                        text = "PinkVoice ${BuildConfig.VERSION_NAME} · ${BuildConfig.VERSION_CODE}",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // ---------------- AI 对话（AI 版才有） ----------------
                    //
                    // 放在**最后**，而且**默认折叠**。
                    //
                    // AI 设置有十几项，平时用不上 ——
                    // 铺开的话面板会长到三四屏；藏进别的页面又多一次点击。
                    // 折叠是中间那档：平时一屏就够，想改时点一下就在原地展开。
                    if (aiEntry != null) {
                        aiEntry.settingsHeader(aiExpanded) { onAiExpandedChange(!aiExpanded) }
                        AnimatedVisibility(
                            visible = aiExpanded,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            aiEntry.settingsContent()
                        }
                    }
                }
                }
        }
    }
}

/**
 * 分组标题。
 *
 * 比 [SectionLabel] 大一号——面板里有两层结构（组 / 组内的项），
 * 全用同一个字号就分不清哪条是组、哪条是项。
 *
 * 上边距 12 dp：组与组之间要断开，组内的项就贴着走
 * （内容行距只有 6 dp）。
 */
@Composable
private fun GroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.padding(top = 12.dp),
    )
}

/**
 * 面板内容的最大高度。
 *
 * 比屏幕矮一截：给顶部留出状态栏/手势条的位置。
 * 内容超过这个高度就靠滚动消化，不会被裁掉。
 *
 * **键盘弹起来的时候要再矮一截** —— AI 设置页里有输入框，
 * 面板还按整屏算高度的话，最下面的输入框就永远被键盘压着。
 */
@Composable
private fun maxSheetHeight(): Dp {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val density = LocalDensity.current
    val imePx = WindowInsets.ime.getBottom(density)
    val imeDp = with(density) { imePx.toDp().value }
    return (screenHeightDp - 72 - imeDp).coerceAtLeast(240f).dp
}

/**
 * 一条带标签和数值的滑块。
 *
 * 布局和 iOS 一样（`HStack { 文案 … 数值 }` + 滑块）：
 * **标签和数值一行，滑块在下面一行**。
 *
 * ## 为什么数值挪到标签那行
 *
 * 以前数值在滑块右边，标签在滑块上面 —— 于是每条滑块占两行，
 * 而且滑块被数值那一列挤短了（还得多留一列固定宽度）。
 *
 * 挪上去之后：滑块是整行宽的（拖起来更准），
 * 面板也能少滚一屏。
 *
 * 五个滑块（返听音量 / 降噪 / 人声增强 / 频率下限 / 频率上限）共用，
 * 所以样式必须一样。
 */
@Composable
private fun LabeledSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    enabled: Boolean,
    label: String,
    valueText: String,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    /** 离散档位数（0 = 连续）。频率滑块按 10 Hz 一档。 */
    steps: Int = 0,
) {
    // 品牌粉。滑块是**填充的图形**（不是文字），
    // 所以用描边档那档粉 —— 白底上 3.76:1，达图形元素要的 3:1。
    val accent = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.outline
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = valueText,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PinkSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled,
            accent = if (enabled) accent else MaterialTheme.colorScheme.outline,
            trackColor = track,
            stateDescription = valueText,
            modifier = Modifier.fillMaxWidth(),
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

// 频率滑块的档位 —— 和 iOS 的两个滑块一个范围（40…400 / 100…1000），
// 每一档 10 Hz。
private const val MIN_SLIDER_HZ = 40f
private const val MAX_MIN_SLIDER_HZ = 400f
private const val MIN_MAX_SLIDER_HZ = 100f
private const val MAX_SLIDER_HZ = 1000f

/** 下限滑块的离散档数（(400−40)/10 − 1）。 */
private const val MIN_SLIDER_STEPS = 35

/** 上限滑块的离散档数（(1000−100)/10 − 1）。 */
private const val MAX_SLIDER_STEPS = 89
