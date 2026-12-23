package com.vera.pinkvoice.ui

import android.Manifest
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.audio.AudioOutputInfo
import com.vera.pinkvoice.audio.EngineStatus
import com.vera.pinkvoice.audio.LatencyInfo
import com.vera.pinkvoice.audio.NoiseGate
import com.vera.pinkvoice.audio.PianoPlayer
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.PitchStats
import com.vera.pinkvoice.Prefs
import com.vera.pinkvoice.audio.ReplayAction
import com.vera.pinkvoice.audio.AnalysisTiming
import com.vera.pinkvoice.audio.VoiceEngine
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

private data class Readout(
    val note: String = "--",
    val cents: Float = 0f,
    val hz: Float = 0f,
    val level: Float = 0f,
    val voiced: Boolean = false,
    /** 窗口内的平均音高（Hz），无则 null。 */
    val avgHz: Float? = null,
    /** 窗口内音高的 5 百分位（Hz），无则 null。 */
    val p5Hz: Float? = null,
    /** 窗口内音高的 95 百分位（Hz），无则 null。 */
    val p95Hz: Float? = null,
    /** 窗口内的平均响度（dBFS）。 */
    val avgDb: Float = -60f,
    /** 窗口内的响度范围（dB）= 有声帧的 P95 / P5 比值；没有有声帧时为 null。 */
    val loudnessRangeDb: Float? = null,
    /** 窗口内的环境响度（dBFS）；窗口里一帧无声帧都没有时为 null。 */
    val ambientDb: Float? = null,
)

/**
 * 主界面的**内容层**（F0 页 / F1/F2 页）。
 *
 * ## 整页的信息层级（自上而下）
 *
 * ```
 * 1. 头部      品牌标题 + 当前输出设备芯片 + 设置入口   ← 两个页面共用
 * 2. 页面内容  F0 页：读数卡 + 曲线卡
 *              F1/F2 页：频谱图 + F1/F2 轨迹
 * 3. 控制条    监听按钮 + 回放按钮                      ← 两个页面共用
 * 4. 底部导航  F0 │ F1/F2                               ← 页面切换
 * ```
 *
 * 头部、控制条、底部导航、设置面板都由根页面 [PinkVoiceApp] 统一管。
 *
 * 调参类（自动对齐读数、延迟明细、回放窗口、返听音量、降噪、外放提示）
 * 全收进底部设置面板，不占主界面空间。
 */
/**
 * F0 页的内容：读数卡 + 曲线卡。
 *
 * 头部、控制条、底部导航、设置面板都由根页面 [PinkVoiceApp] 统一管 ——
 * 两个页面共用一套外壳，切换时不会一会儿有标题一会儿没有。
 */
@Composable
fun MonitorContent(
    engine: VoiceEngine,
    /**
     * 显示窗口（秒）—— 跟「回放窗口」设置走。
     *
     * 曲线上看到的时间跨度和回放的长度一致，
     * 这样「我要重听刚才那段」时能直接对上。
     */
    windowSeconds: Int = AnalysisTiming.DEFAULT_DISPLAY_SECONDS,
    /**
     * 频率轴的可见范围：曲线上滑动 / 双指缩放可以调。
     *
     * 由根页面 [PinkVoiceApp] 创建并传下来：
     * 设置面板里的「恢复默认」要复位**同一个对象**，
     * 而且放在根上之后，切页（F0 ↔ F1/F2）不会再把用户调好的范围丢掉。
     */
    range: FrequencyRange = rememberFrequencyRange(),
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    val status by engine.status.collectAsState()
    val running = status is EngineStatus.Running
    val replaying by engine.replaying.collectAsState()

    // 曲线和窗口统计看的是同一段 —— 跟着「回放窗口」设置走。
    val windowMs = windowSeconds * 1000L

    // 音量/降噪/回放窗口由根页面统一管（两个页面共用）。

    // 视觉对齐量 = 输出延迟 - 分析延迟（推导见 technical-notes §2）
    //
    // 蓝牙那 390 ms 系统测得到，已经自动算进去了 ——
    // **没有手动补偿滑块**，用户什么都不用拖。
    //
    // 延迟是诊断值，却在界面顶层被 collect —— 每次发布都会让整屏重组
    // （读数卡 + 曲线卡 + 控制条）。这里只在设置面板打开时才订阅它，
    // 主界面对齐量则由引擎以低频（8 Hz）单独发布。
    // 右下角那行「对齐 X ms」删掉了（对齐 iOS 的底部信息条，只留时间跨度）；
    // 对齐量本身仍用于曲线的时间轴偏移。设置面板里的「视觉对齐」读数
    // 后来也删了（诊断区整个去掉）—— 对齐是自动生效的，界面上不用给数字。
    //
    // 引擎每 8 Hz 发布一次这个值。如果在顶层订阅，整屏会跟着重组 8 次/秒
    // ——真机实测这一项就占 17% CPU。所以订阅点下沉到真正需要它的子组件：
    // 曲线自己订阅（只重绘）。

    val textMeasurer = rememberTextMeasurer()
    val palette = LocalVoicePalette.current

    // ---------------- 钢琴参考音 ----------------
    //
    // 点曲线左边的音名，就播那个音 —— 听着参考音唱，是练音准最直接的办法。
    val pianoPlayer = remember { PianoPlayer.shared(context) }

    // 正在播参考音的**截止时刻**（`SystemClock.elapsedRealtime` 的刻度）。
    //
    // 播的时候要把音高分析停掉 —— 否则 App 会把自己的钢琴声
    // 当成用户的声音（钢琴基频弱、泛音响，检测器还可能报出高八度）。
    // 停掉之后画面冻结在弹之前那一帧，弹完自动恢复。
    var referenceNoteUntil by remember { mutableLongStateOf(0L) }

    LaunchedEffect(referenceNoteUntil) {
        val until = referenceNoteUntil
        if (until <= 0L) {
            engine.referenceNotePlaying = false
            return@LaunchedEffect
        }
        engine.referenceNotePlaying = true
        val wait = until - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
        // 下一个音接手时这个 effect 会被取消（key 变了），
        // 走不到这里 —— 所以这里恢复是安全的。
        engine.referenceNotePlaying = false
    }

    // 离开这一页时把标志清掉 ——
    // 否则引擎会一直以为「还在弹」，分析就永远停着。
    DisposableEffect(engine) {
        onDispose { engine.referenceNotePlaying = false }
    }

    // 「点左边音名听琴声」的提示。
    //
    // ## 为什么要有这个提示
    //
    // 左边的音名从外形上看就是坐标轴刻度 ——
    // 不提示的话，用户根本不知道它能点。
    //
    // ## 为什么每次启动都闪一次（不记在 Prefs 里）
    //
    // 只在第一次提示的话，错过提示的人就永远不知道这个功能了。
    // 每次启动闪 4 秒：第一次看到的人靠它知道，
    // 已经知道的人扫一眼就过去了。
    //
    // 用 [rememberSaveable] 而不是 [remember]：切到 F1/F2 页再切回来
    // 不该再闪一次（那一页是**离开**再**回来**，不是重新启动）。
    var showPianoHint by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(PIANO_HINT_MILLIS)
        showPianoHint = false
    }

    // 读数：采样"此刻听到"的那个采样点。
    // 限速到 UI_FRAME_INTERVAL_MS——本机屏幕是 120 Hz，withFrameNanos 会按
    // 120 Hz 唤醒，而读数是慢变量，30 fps 完全够用。
    var readout by remember { mutableStateOf(Readout()) }
    // **键里要带 `windowMs`**：否则监听中把「回放窗口」从 10 秒改成 30 秒时，
    // 曲线用的是新窗口，而这里的平均音高/音域/响度还按旧窗口算 ——
    // 注释里写着「曲线上的平均线和读数里的平均永远对得上」，实际对不上。
    LaunchedEffect(running, windowMs) {
        if (!running) return@LaunchedEffect
        while (true) {
            delay(UI_FRAME_INTERVAL_MS)
            run {
                val offsetMs = engine.autoOffsetMs.value
                val endNs =
                    engine.history.latestTimeNs - offsetMs.toLong() * 1_000_000L
                val s = engine.history.sampleAt(endNs)
                val next = if (s == null || !PitchStats.isAudible(s.hz, s.clarity, s.rms)) {
                    Readout()
                } else {
                    val midi = PitchMath.hzToMidiInt(s.hz.toDouble())
                    Readout(
                        note = PitchMath.midiToName(midi),
                        cents = PitchMath.centsOffNearest(s.hz.toDouble()).toFloat(),
                        hz = s.hz,
                        level = rmsToRatio(s.rms),
                        voiced = true,
                    )
                }
                // 窗口统计：音高分布与响度。窗口和曲线看到的是同一段，
                // 所以"曲线上的平均线"和"读数里的平均"永远对得上。
                val windowStart = endNs - windowMs * 1_000_000L
                val stats = engine.history.statsIn(windowStart, endNs)
                val nextWithStats = next.copy(
                    avgHz = stats.avgHz,
                    p5Hz = stats.p5Hz,
                    p95Hz = stats.p95Hz,
                    avgDb = rmsToDb(stats.avgRms),
                    loudnessRangeDb = stats.loudnessRangeDb,
                    // 0 = 窗口里没有无声帧 → 没有环境数据（不是"房间很安静"）
                    ambientDb = if (stats.ambientRms > 0f) rmsToDb(stats.ambientRms) else null,
                )

                val cur = readout
                if (nextWithStats.note != cur.note ||
                    abs(nextWithStats.cents - cur.cents) > 2f ||
                    nextWithStats.voiced != cur.voiced ||
                    abs(nextWithStats.level - cur.level) > 0.01f ||
                    nextWithStats.avgHz != cur.avgHz ||
                    nextWithStats.p5Hz != cur.p5Hz ||
                    nextWithStats.p95Hz != cur.p95Hz ||
                    abs(nextWithStats.avgDb - cur.avgDb) > 0.3f ||
                    dbChanged(nextWithStats.loudnessRangeDb, cur.loudnessRangeDb) ||
                    dbChanged(nextWithStats.ambientDb, cur.ambientDb)
                ) {
                    readout = nextWithStats
                }
            }
        }
    }

    // 运行时保持屏幕常亮
    //
    // ## `onDispose` 里必须也清掉
    //
    // 之前 `onDispose { }` 是空的：在 F0 开始监听 → 切到别的页面
    // （`MonitorContent` 离开组合，effect 被 dispose）→ 在根页面按停止 ——
    // 没有任何代码去 `clearFlags`，**屏幕永远常亮**，
    // 直到切回 F0 或 Activity 重建。用户根本不会想到是这里漏的。
    DisposableEffect(running) {
        val window = activity?.window
        if (running) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            // 头部底 8 + 这里 4 = 12 dp；卡片之间 12；底部 12 + 控制条顶 0 = 12。
            .padding(top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------------- 读数卡 ----------------
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (readout.voiced) readout.note else "—",
                        fontSize = 50.sp,
                        // 行高**显式指定**：不写的话行盒高度由字体度量决定，
                        // 而「—」和「F#3」解析出的字体可能不同，行盒差几 dp，
                        // 整张卡片就会跟着一高一低（踩过一次，见 `noteNames`）。
                        lineHeight = 64.sp,
                        fontWeight = FontWeight.Bold,
                        // 大音名按当前音高所在参考区着色：女声区粉色、
                        // 中性区粉色、男声区蓝色。
                        // 坐标轴刻度用的是同一个判定，两处颜色永远对得上。
                        color = if (readout.voiced) {
                            bandColorOf(readout.hz, palette)
                        } else {
                            MaterialTheme.colorScheme.outline
                        },
                    )
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(
                            text = if (readout.voiced) "${readout.hz.roundToInt()} Hz" else "静音",
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (readout.voiced) {
                                "${if (readout.cents >= 0) "+" else ""}${readout.cents.roundToInt()} cent"
                            } else {
                                "未检出音高"
                            },
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = centsColor(readout.cents, readout.voiced, palette),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    LevelMeter(readout.level)
                }
                CentsGauge(
                    cents = readout.cents,
                    voiced = readout.voiced,
                    textMeasurer = textMeasurer,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 窗口统计：**一行五格**，每格固定三行 —— 标签 / 值 / 单位。
                //
                // ## 为什么单位要单独一行、而且一行都不能少
                //
                // 卡片高度**必须恒定**。以前音域那格是「音名 + 频率」挤一行、
                // 放不下时把频率挪到第三行 —— 于是**有数据三行、没数据两行**，
                // 10 秒窗口一断声整张卡片就矮一截，用起来像在跳。
                //
                // 现在每格都是三行：值单独一行、单位（或音名的频率）一行，
                // 没有单位时填不换行空格占位。这样无论有没有数据、数字多长，
                // 高度都一样；顺带也不会因为「G#3 349 Hz」超宽而折行。
                //
                // 其它两条规矩：
                // - **等宽**（`weight(1f)`）：以前用 `SpaceBetween`，
                //   每格宽度跟着内容走，五列的标签就对不齐了。
                // - **音域的两个音名各按自己所在参考区上色**：低端在男声区是蓝的、
                //   中间中性区是粉的、高端在女声区是粉的 —— 跨过边界时一眼就能看出来。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    // 平均音高：音名（E3）+ 频率（220 Hz）。
                    // 音名由同一个 avgHz 换算，和下面那个频率、以及曲线上那条
                    // 虚线指的是同一个音，不会出现"读数说 E3、曲线在别处"的情况。
                    // 音名按所在音域着色——和曲线上那条平均线同色。
                    StatChip(
                        modifier = Modifier.weight(1f),
                        label = "平均音高",
                        value = readout.avgHz?.let { PitchMath.hzToNoteName(it.toDouble()) } ?: "—",
                        sub = readout.avgHz?.let { "${it.roundToInt()} Hz" },
                        valueColor = readout.avgHz?.let { bandColorOf(it, palette) }
                            ?: MaterialTheme.colorScheme.onSurface,
                    )
                    // 音域：P5–P95 的音名，频率在下面一行。
                    val p5 = readout.p5Hz
                    val p95 = readout.p95Hz
                    StatChip(
                        modifier = Modifier.weight(1f),
                        label = "音域",
                        value = if (p5 != null && p95 != null) {
                            buildAnnotatedString {
                                withStyle(SpanStyle(color = bandColorOf(p5, palette))) {
                                    append(PitchMath.hzToNoteName(p5.toDouble()))
                                }
                                append("–")
                                withStyle(SpanStyle(color = bandColorOf(p95, palette))) {
                                    append(PitchMath.hzToNoteName(p95.toDouble()))
                                }
                            }
                        } else {
                            AnnotatedString("—")
                        },
                        sub = if (p5 != null && p95 != null) {
                            "${p5.roundToInt()}–${p95.roundToInt()} Hz"
                        } else {
                            null
                        },
                    )
                    StatChip(
                        modifier = Modifier.weight(1f),
                        label = "平均响度",
                        value = "${readout.avgDb.roundToInt()}",
                        sub = "dB",
                    )
                    // 响度范围：有声帧的 P95 / P5 比值（dB）——
                    // "说话时最响和最轻差多少"。只算有声帧：把静音算进去，
                    // 范围会变成"从底噪到最响"，那不是说话时的动态。
                    StatChip(
                        modifier = Modifier.weight(1f),
                        label = "响度范围",
                        value = readout.loudnessRangeDb?.roundToInt()?.toString() ?: "—",
                        sub = if (readout.loudnessRangeDb != null) "dB" else null,
                    )
                    // 环境响度：用户没出声时房间有多吵。
                    // 和"平均响度"分开是因为两者的分母不同：
                    // 平均响度算的是整段（人声 + 静音），环境响度只算无声的那些帧。
                    StatChip(
                        modifier = Modifier.weight(1f),
                        label = "环境响度",
                        // null = 窗口里没有无声帧，不是"房间很安静"
                        value = readout.ambientDb?.let { "${it.roundToInt()}" } ?: "—",
                        sub = readout.ambientDb?.let { "dB" },
                    )
                }
            }
        }

        // ---------------- 曲线卡 ----------------
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = androidx.compose.foundation.BorderStroke(1.dp, palette.cardBorder),
        ) {
            // 卡片分成两段：曲线（占满剩余空间）+ 底部信息条。
            //
            // 之前底部信息是用 `align(BottomStart)` 压在曲线上的——
            // 窄屏（360 dp 那种）上信息条会变高，然后**盖住**曲线的底部。
            // 改成 Column 分段后，结构上就不可能重叠：
            // 曲线在 weight(1f) 的 Box 里，信息条在它下面，各占各的。
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    PitchCurve(
                        history = if (replaying) engine.replayCurveHistory else engine.history,
                        offsetMs = engine.autoOffsetMs.collectAsState().value.toLong(),
                        windowMs = windowMs,
                        modifier = Modifier
                            .fillMaxSize()
                            // 底部 8 dp 的标签留位在 PitchCurve 的 BOTTOM_LABEL_DP 里，
                            // 这里不再额外加下边距。
                            .padding(start = 14.dp, end = 14.dp, top = 12.dp),
                        textMeasurer = textMeasurer,
                        active = running,
                        avgHz = readout.avgHz,
                        range = range,
                        replayFreezeEndNs = if (replaying) engine.replayCurveEndNs() else null,
                        replayProgressProvider = { engine.replayCursorFraction() },
                        // 点左边的音名 → 播那个音。
                        onNoteTap = { midi ->
                            val durationMs = pianoPlayer.play(midi)
                            if (durationMs > 0) {
                                referenceNoteUntil =
                                    SystemClock.elapsedRealtime() + durationMs
                            }
                        },
                    )

                    // 「点左边音名听琴声」的提示：浮在绘图区左上角。
                    //
                    // 为什么不放在底部信息条里：那一行已经装了
                    // 「90–300 Hz (B2–D4)」和「10 秒」，
                    // 再塞一句提示会把频率范围挤掉（窄屏上会折行）。
                    if (showPianoHint) {
                        Text(
                            text = "点左边音名听琴声",
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                // 让开左边的音名列（22 dp）和顶部固定的「女声」标签。
                                .padding(start = 30.dp, top = 28.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                // 底部信息条：频率范围（带音名）/ 时间跨度，一行。
                //
                // 原来这里还有一句图例（"虚线 = 平均音高 · 实线 = 当前音高"），
                // 窄屏放不下会折行，压到曲线上；压短了也还是占地方。
                // 直接删掉——虚线和实线的含义在设置面板里有说明，
                // 曲线本身还有颜色区分（虚线/实线 + 圆点），不至于看不懂。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        // 与绘图区左右边缘对齐（卡片内边距 14 + 坐标栏 左 22 / 右 26）。
                        // 右边 40 = 14 + 26，和 iOS 一样对齐到色带右缘。
                        .padding(start = 36.dp, end = 40.dp)
                        // 行底留白 8 dp：和顶部那 8 dp 的标签留位等宽，
                        // 文字上下看起来才是居中的。
                        .padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    // 频率范围。点一下回到默认。
                    FrequencyRangeChip(range = range)
                    // 时间跨度 —— 跟频谱图、回放长度用同一个窗口。
                    //
                    // 「对齐 X ms」删了：底部信息条对齐 iOS，只留时间跨度 ——
                    // 这样「10 秒」才能和绘图区右缘对齐。对齐量仍然生效
                    // （曲线的时间轴偏移），数值在设置面板里。
                    Text(
                        text = "${windowSeconds} 秒",
                        fontSize = 11.sp,
                        // 行高显式钉住（不写会继承 24 sp，把整行撑高）。
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }

        (status as? EngineStatus.Error)?.let { err ->
            Text(
                text = err.message,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }

}

/** UI 刷新限速：30 fps。屏幕是 120 Hz，但曲线与读数都是慢变量。 */
private const val UI_FRAME_INTERVAL_MS = 33L

/** 「点左边音名听琴声」提示停留的时长（毫秒）。 */
private const val PIANO_HINT_MILLIS = 4000L

/**
 * 设备变化后等多久再读。
 *
 * 系统切换音频路由是异步的：AudioDeviceCallback 先回调，
 * 路由过一会儿才定。读太早会拿到还没切换的旧设备。
 */
internal const val DEVICE_SETTLE_MS = 400L

/**
 * 曲线窗口时长（ms）—— **默认值**。
 *
 * 曲线和"窗口平均"必须用同一个窗口，否则两个数对不上——
 * 曲线上的平均线会和读数里显示的平均频率不在同一段数据上。
 *
 * 实际用的是「回放窗口」设置里的秒数（10 / 20 / 30），
 * 这样图形上看到的和回放播出来的是同一段。
 */
const val CURVE_WINDOW_MS = AnalysisTiming.DEFAULT_DISPLAY_SECONDS * 1000L

/** 主题模式的中文名。 */
val ThemeMode.displayName: String
    get() = when (this) {
        ThemeMode.System -> "跟随系统"
        ThemeMode.Light -> "浅色"
        ThemeMode.Dark -> "深色"
    }

/**
 * 输出设备芯片。
 *
 * 这一格说的是「输出到哪儿」（设备），不是「当前在干什么」（状态）——
 * 和 iOS 一样：内置扬声器显示「扬声器」，蓝牙 / 有线显示设备名。
 * （以前这里用「⚠ 仅监测」表达「没接耳机所以关闭了返听」——
 * 但那把设备名和状态挤到了一格，还让人以为扬声器本身有问题。）
 *
 * 返听能不能用由「有没有耳机」决定，说明放在设置面板里。
 */
@Composable
internal fun DeviceChip(
    device: AudioOutputInfo.Device,
    onClick: () -> Unit,
) {
    val label = when (device.kind) {
        AudioOutputInfo.Kind.BLUETOOTH ->
            device.name.ifBlank { "蓝牙耳机" }
        AudioOutputInfo.Kind.WIRED ->
            device.name.ifBlank { "有线耳机" }
        AudioOutputInfo.Kind.SPEAKER -> "扬声器"
        AudioOutputInfo.Kind.OTHER -> device.name.ifBlank { "未知设备" }
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * 读数卡里的一格统计：**标签 / 值 / 单位**，固定三行。
 *
 * ## 为什么必须是三行
 *
 * 卡片高度**必须恒定**。以前单位跟值挤一行、放不下才换行，
 * 于是「有数据 / 没数据」「数字长 / 数字短」都会改变格子的行数 ——
 * 整张卡片就跟着一高一低地跳。
 *
 * 现在没有单位的那一格填一个**不换行空格**：行数永远是 3，
 * 高度也就永远是同一个。
 *
 * [modifier] 一般是 `Modifier.weight(1f)` —— 同排几格等宽，标签才会对齐。
 *
 * 需要**一段文字里多种颜色**（音域的两个音名各按音域上色）时，
 * 用下面那个收 [AnnotatedString] 的重载。
 */
@Composable
private fun StatChip(
    label: String,
    value: String,
    sub: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
) {
    StatChip(
        label = label,
        value = AnnotatedString(value),
        sub = sub,
        modifier = modifier,
        baseColor = valueColor,
    )
}

/**
 * 同上，但数值是一段带样式的文字。
 *
 * [baseColor] 是**没有单独指定颜色**的那些字的颜色（比如音域中间那个连接号）。
 */
@Composable
private fun StatChip(
    label: String,
    value: AnnotatedString,
    sub: String? = null,
    modifier: Modifier = Modifier,
    baseColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 三行都显式指定行高：行盒高度不再由字形/字体回退决定，
        // 卡片高度才是恒定的（音名已经改用 ASCII `#`，这里是第二道保险）。
        Text(
            text = label,
            fontSize = 10.sp,
            lineHeight = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Medium,
            color = baseColor,
            maxLines = 1,
        )
        // 单位行永远占位：没有单位时用不换行空格，卡片高度才不会跳。
        Text(
            text = sub ?: "\u00A0",
            fontSize = 10.sp,
            lineHeight = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** RMS 转成 0..1 的显示比例（-60dB..-10dB 映射到 0..1）。 */
private fun rmsToRatio(rms: Float): Float {
    val db = 20f * log10(max(rms, 1e-6f))
    return ((db + 60f) / 50f).coerceIn(0f, 1f)
}

/**
 * 降噪的默认门限（dBFS）。
 *
 * -50 dB：比室内底噪（约 -60 dB）高一点，
 * 安静说话不会被切掉，但空调、风扇那种持续底噪会被压下去。
 */
/**
 * 默认降噪强度（0..1）。
 *
 * **从共享核心读** —— 之前这里自己算了一份（-50 dBFS），
 * 而 iOS 默认是 0（完全旁路），两端默认听感不一致。
 */
internal val DEFAULT_NOISE_LEVEL: Float = NoiseGate.DEFAULT_LEVEL

/**
 * 降噪强度对应的门限（dBFS）。
 *
 * 和 [com.vera.pinkvoice.audio.NoiseGate] 里的映射保持一致：
 * 0 → -70 dB（等于不处理），1 → -25 dB。
 */
internal fun noiseGateThresholdDb(level: Float): Float =
    NoiseGate.MIN_THRESHOLD_DB +
        (NoiseGate.MAX_THRESHOLD_DB - NoiseGate.MIN_THRESHOLD_DB) * level.coerceIn(0f, 1f)

/**
 * RMS 转成 dBFS。
 *
 * 底噪在 -60 dB 附近（真机实测静音时 rms ≈ 0.0009 → -61 dB），
 * 所以下限取 -60 dB：再往下都是底噪，显示出来没有意义。
 */
private fun rmsToDb(rms: Float): Float =
    (20f * log10(max(rms, 1e-6f))).coerceAtLeast(-60f)

/**
 * 两个**可空**的 dB 值是否"肉眼可见地"变了。
 *
 * 环境响度可能是 null（窗口里没有无声帧），和数值之间切换也算变化 ——
 * 否则界面会一直显示上一次的数。
 */
private fun dbChanged(a: Float?, b: Float?, eps: Float = 0.3f): Boolean =
    if (a == null || b == null) a != b else abs(a - b) > eps

private fun centsColor(cents: Float, voiced: Boolean, palette: VoicePalette): Color {
    if (!voiced) return palette.axisLabel
    return when {
        abs(cents) <= 10f -> palette.inTune
        abs(cents) <= 25f -> palette.nearTune
        else -> palette.offTune
    }
}
