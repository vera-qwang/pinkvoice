package com.vera.pinkvoice.ui

import android.Manifest
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.vera.pinkvoice.Prefs
import com.vera.pinkvoice.audio.AudioOutputInfo
import com.vera.pinkvoice.audio.EngineStatus
import com.vera.pinkvoice.audio.ReplayAction
import com.vera.pinkvoice.audio.VoiceEngine
import kotlinx.coroutines.delay

/**
 * 一个导航页的内容。
 *
 * 主版只有 F0 / F1/F2；AI 版通过 flavor 源集里的 `rememberAiTabs()`
 * 额外返回一个「对话」页。主代码只认这个 spec，不引用任何 AI 类 ——
 * 这样离线 APK 里不会编译进网络/识别代码。
 */
class AppTabSpec(
    val tab: AppTab,
    val content: @Composable () -> Unit,
)

/**
 * App 的根页面。
 *
 * ## 结构
 *
 * ```
 * ┌──────────────────────────────┐
 * │ 头部：品牌 + 设备 + 设置       │  ← 两个页面共用
 * ├──────────────────────────────┤
 * │                              │
 * │ 页面内容（F0 或 F1/F2）       │  ← 各页面只管内容
 * │                              │
 * ├──────────────────────────────┤
 * │ 控制条：监听 / 回放            │  ← 两个页面共用
 * ├──────────────────────────────┤
 * │ 底部导航：F0 │ F1/F2           │  ← 页面切换
 * └──────────────────────────────┘
 * ```
 *
 * 头部和控制条**共享**是关键：之前两个页面各画各的，
 * 切换时一会儿有标题一会儿没有，控件位置也跳来跳去。
 *
 * AI 版（flavor `ai`）会在底部导航补一个「对话」页，并在该页隐藏控制条
 * （AI 版在控制条上多一个对话按钮）；主版仍然是上图的两页结构。
 */
@Composable
fun PinkVoiceApp(
    engine: VoiceEngine,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
) {
    val palette = LocalVoicePalette.current
    val context = LocalContext.current
    val audioManager = remember {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    var tab by rememberSaveable { mutableStateOf(AppTab.F0) }

    // ---------------- 设备 ----------------
    //
    // 头部要显示"当前输出到哪"，控制条也要据此决定能不能返听。
    var device by remember { mutableStateOf(AudioOutputInfo.current(audioManager)) }

    // **没有外接耳机就不返听**。
    //
    // 手机内置扬声器返听时，麦克风会拾取自己的监听声形成正反馈啸叫，
    // 分析到的也是被延迟污染的声音。与其把音量限到 35% 还留着这个坑，
    // 不如直接不返听——只做音高监测，接上耳机自动恢复。
    val monitoringAvailable = device.kind != AudioOutputInfo.Kind.SPEAKER

    // 实时检测输出设备变化。
    //
    // 系统切换音频路由是异步的（设备回调先到、路由后定），
    // 所以回调里延迟一小会儿再读一次，读到的才是真正生效的设备。
    DisposableEffect(audioManager) {
        val handler = Handler(Looper.getMainLooper())
        var pending: Runnable? = null
        lateinit var scheduleRefresh: () -> Unit
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                scheduleRefresh()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                scheduleRefresh()
            }
        }
        scheduleRefresh = {
            pending?.let { handler.removeCallbacks(it) }
            val r = Runnable {
                pending = null
                device = AudioOutputInfo.current(audioManager)
            }
            pending = r
            handler.postDelayed(r, DEVICE_SETTLE_MS)
        }
        audioManager.registerAudioDeviceCallback(callback, handler)
        onDispose {
            pending?.let { handler.removeCallbacks(it) }
            audioManager.unregisterAudioDeviceCallback(callback)
        }
    }

    // 设备变化后要重新判定能不能返听。运行中切换会用引擎的运行时接口
    // 立刻关掉/开启返听通道——蓝牙耳机被拔掉时必须马上关，
    // 否则声音会从手机扬声器播出来，麦克风再拾取形成啸叫。
    LaunchedEffect(monitoringAvailable) {
        engine.applyMonitoringEnabled(monitoringAvailable)
    }

    // ---------------- 设置项 ----------------
    var showSettings by rememberSaveable { mutableStateOf(false) }

    // AI 那一组在设置面板里是不是展开的。
    //
    // 放在**根页面**（不是设置面板里）：面板一关，
    // 里面的 `rememberSaveable` 就跟着没了 —— 用户每次打开设置
    // 都要重新点开一次 AI 分组。
    var aiSettingsExpanded by rememberSaveable { mutableStateOf(false) }

    // 返听音量 0..2（0%–200%），默认 100%（持久化，对齐 iOS）
    var gain by remember { mutableFloatStateOf(Prefs.monitorGain(context, 1.0f)) }
    // 返听降噪强度：只影响耳朵里听到的，不影响曲线（持久化，对齐 iOS）
    var noiseLevel by remember {
        mutableFloatStateOf(Prefs.noiseReductionLevel(context, DEFAULT_NOISE_LEVEL))
    }
    // 人声增强强度：自动把人声提到舒服的音量，并补一点清晰度。
    // 存进偏好里 —— 耳朵里的手感不该每次开 App 都重置。
    var voiceEnhance by remember {
        mutableFloatStateOf(
            Prefs.voiceEnhanceLevel(context, VoiceEngine.DEFAULT_VOICE_ENHANCE_LEVEL)
        )
    }
    // 采集模式：录进来的信号要不要先让系统处理一遍。
    //
    // 存进偏好里 —— 它**改变信号本身**，用户选过一次，
    // 下次开 App 不该又悄悄变回去（会以为 App 变了）。
    var captureMode by remember {
        mutableStateOf(
            Prefs.captureMode(context, VoiceEngine.CaptureMode.RAW)
        )
    }
    // 回放窗口长度（秒）。存进偏好里——用户明确选过的选项，
    // 不该每次开 App 都退回默认。
    var replayWindow by remember {
        mutableIntStateOf(
            Prefs.replayWindowSeconds(context, VoiceEngine.DEFAULT_REPLAY_SECONDS)
        )
    }

    // 频率轴的可见范围放在根上——
    // 设置面板里的「恢复默认」要复位**同一个对象**，
    // 而且放在根上之后，切页（F0 ↔ F1/F2）不会再把用户调好的范围丢掉。
    val savedRange = remember { Prefs.frequencyRange(context) }
    val freqRange = rememberFrequencyRange(
        initialMin = savedRange.first,
        initialMax = savedRange.second,
    )

    // AI 版在这里拿到 AI 对话入口；主版返回 null，
    // 所以主版既没有「对话」标签，监测页上也没有 AI 按钮。
    //
    // 只调用一次 —— 它内部的 remember 会创建对话 controller，
    // 调用两次会造出两个 controller（两个连接 / 两个请求）。
    val aiEntry = rememberAiEntry(engine)

    LaunchedEffect(gain) {
        engine.monitorGain = gain
        Prefs.setMonitorGain(context, gain)
    }
    LaunchedEffect(noiseLevel) {
        engine.noiseReductionLevel = noiseLevel
        Prefs.setNoiseReductionLevel(context, noiseLevel)
    }
    LaunchedEffect(voiceEnhance) {
        engine.voiceEnhanceLevel = voiceEnhance
        Prefs.setVoiceEnhanceLevel(context, voiceEnhance)
    }
    LaunchedEffect(captureMode) {
        engine.captureMode = captureMode
        Prefs.setCaptureMode(context, captureMode)
    }
    LaunchedEffect(replayWindow) {
        engine.replayWindowSeconds = replayWindow
        Prefs.setReplayWindowSeconds(context, replayWindow)
    }
    LaunchedEffect(freqRange.min, freqRange.max) {
        Prefs.setFrequencyRange(context, freqRange.min, freqRange.max)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(palette.backgroundTop, palette.backgroundBottom),
                ),
            )
            // 安全区在根上处理：导航栏要贴着屏幕底边，
            // 但内容不能被状态栏/手势条盖住。
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        AppHeader(
            device = device,
            monitoringAvailable = monitoringAvailable,
            onSettings = { showSettings = true },
        )

        Box(Modifier.weight(1f)) {
            // 两页的图形都按「回放窗口」显示 ——
            // 图形上看到的，就是回放会播出来的。
            val tabs = listOf(
                AppTabSpec(AppTab.F0) {
                    MonitorContent(
                        engine = engine,
                        windowSeconds = replayWindow,
                        range = freqRange,
                    )
                },
                AppTabSpec(AppTab.FORMANTS) {
                    FormantContent(engine = engine, windowSeconds = replayWindow)
                },
            )

            val current = tabs.firstOrNull { it.tab == tab } ?: tabs.first()
            current.content()
        }

        // AI 对话直接放在监测页的控制条里 ——
        // 没有单独的「对话」页：语音对话是**边练边说**的事，
        // 切到别的页面反而把「看着自己的曲线说话」这件事拆开了。
        ControlBar(engine = engine, aiEntry = aiEntry)

        AppNavBar(
            current = tab,
            tabs = listOf(AppTab.F0, AppTab.FORMANTS),
            onSelect = { tab = it },
        )
    }

    if (showSettings) {
        SettingsSheet(
            onDismiss = { showSettings = false },
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            noiseLevel = noiseLevel,
            onNoiseLevelChange = { noiseLevel = it },
            voiceEnhance = voiceEnhance,
            onVoiceEnhanceChange = { voiceEnhance = it },
            gain = gain,
            onGainChange = { gain = it },
            captureMode = captureMode,
            onCaptureModeChange = { newMode ->
                captureMode = newMode
                Prefs.setCaptureMode(context, newMode)
                // 采集源和系统效果都写在建录音器那一刻 ——
                // 换模式必须重建整个录音器。
                engine.restartWithMode(newMode)
            },
            replayWindow = replayWindow,
            onReplayWindowChange = { replayWindow = it },
            range = freqRange,
            // AI 版的「AI 对话」：设置菜单里的一个**折叠分组**（主版是 null）。
            aiEntry = aiEntry,
            aiExpanded = aiSettingsExpanded,
            onAiExpandedChange = { aiSettingsExpanded = it },
        )
    }
}

/**
 * 头部：品牌 + 设备状态 + 设置入口。
 *
 * 两个页面共用同一个 —— 之前训练页自己画了一个「元音训练」标题，
 * 和这里的样式对不上，切换时明显跳。
 */
@Composable
private fun AppHeader(
    device: AudioOutputInfo.Device,
    monitoringAvailable: Boolean,
    onSettings: () -> Unit,
) {
    val palette = LocalVoicePalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 标题分两段："Pink" 用品牌粉，"Voice" 保持中性色。
        // 用富文本而不是两段 Text，否则两者的基线会差一点点。
        Text(
            text = androidx.compose.ui.text.buildAnnotatedString {
                withStyle(
                    androidx.compose.ui.text.SpanStyle(
                        color = palette.trace,
                        fontWeight = FontWeight.Bold,
                    ),
                ) {
                    append("Pink")
                }
                withStyle(
                    androidx.compose.ui.text.SpanStyle(
                        color = MaterialTheme.colorScheme.onBackground,
                        fontWeight = FontWeight.Bold,
                    ),
                ) {
                    append("Voice")
                }
            },
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.weight(1f))
        DeviceChip(device, onSettings)
        IconButton(onClick = onSettings) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "设置",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 控制条：监听 / 回放。
 *
 * 两个页面共用 —— 麦克风是全局的事，不该每页各画一套。
 */
@Composable
private fun ControlBar(
    engine: VoiceEngine,
    aiEntry: AiEntry?,
) {
    val context = LocalContext.current
    // rationale 要用 Activity 查——LocalContext 可能是包装过的，取不到就查不到。
    val activity = remember(context) { context.findActivity() }
    val status by engine.status.collectAsState()
    val running = status is EngineStatus.Running
    val replaying = engine.replaying.collectAsState().value

    // 引擎的两个**非致命**提示通道。
    //
    // 以前这两件事都是靠 `EngineStatus.Error` 表达的，但那会把整个界面变成错误态：
    // 控制条用 `status is Running` 判断「停止监听」按钮，
    // 状态一变成 Error，按钮就变回「开始监听」——
    // 用户在一个**还在正常运行**的引擎上看到「开始监听」，再点会撞上
    // 「上一次采集线程还没退出」的闸门，报一个莫名其妙的错。
    //
    // 所以引擎改成用独立的提示通道报「非致命」的问题，界面在这里显示出来。
    val replayError by engine.replayError.collectAsState()
    val monitorWarning by engine.monitorWarning.collectAsState()

    // ---------------- 麦克风权限（三态） ----------------
    //
    // 以前只有一个 granted 开关，分不出两种很不一样的情况：
    // 「还没申请过」和「被永久拒绝了」。
    // 这两种情况调 launch() 都会**立刻返回 denied、什么都不弹**——
    // 按钮看着能点，实际毫无反应，App 里也没有任何地方能去系统设置开权限。
    var permission by remember { mutableStateOf<MicPermissionState>(MicPermissionState.NeedsRequest) }
    // 权限相关的提示（永久拒绝时告诉用户去哪儿开）
    var permissionHint by remember { mutableStateOf<String?>(null) }
    // 拒绝过一次、还能再问时：先在 App 里说明为什么要麦克风
    var showRationale by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        // 申请回调：只有在这个时机才能区分「从没问过」和「被永久拒绝」——
        // 两种情况下 shouldShowRationale 都是 false。
        permission = MicPermission.decide(
            granted = granted,
            rationale = activity.shouldShowMicRationale(),
            requestDenied = !granted,
            previous = permission,
        )
        if (!granted) {
            permissionHint = if (permission == MicPermissionState.PermanentlyDenied) {
                "系统不会再弹出麦克风申请框了，请到系统设置里手动开启。"
            } else {
                "没有麦克风权限，监听无法启动。"
            }
        }
    }

    // 从系统设置返回后要重新检查权限。
    //
    // 用户在设置里把麦克风打开后回到 App，按钮必须立刻变回「开始监听」，
    // 而不是还停在「去系统设置」，让人以为没生效再点一次。
    val lifecycleOwner = activity as? LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val next = MicPermission.decide(
                    granted = context.hasMicPermission(),
                    rationale = activity.shouldShowMicRationale(),
                    previous = permission,
                )
                permission = next
                if (next == MicPermissionState.Granted) {
                    // 已经在设置里开好了，之前的提示就没用了。
                    permissionHint = null
                }
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    // 回放提示（比如"还没录到东西"），null = 不显示
    var replayHint by remember { mutableStateOf<String?>(null) }
    // 提示显示几秒后自动消失——一直挂着占地方
    LaunchedEffect(replayHint) {
        if (replayHint != null) {
            delay(3000)
            replayHint = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            // 按钮间距和 iOS 一样是 8 dp。
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    when {
                        running -> engine.stop()
                        permission == MicPermissionState.Granted -> engine.start()
                        permission == MicPermissionState.PermanentlyDenied -> {
                            // 系统不会再弹申请框了，再调 launch() 也是白调——
                            // 直接把用户送到系统设置页，那儿才有开关。
                            permissionHint = "系统已不再弹出麦克风申请框，" +
                                "请在系统设置里手动开启「麦克风」权限。"
                            openAppSettings(context)
                        }
                        else -> {
                            // 还没申请过 → 直接弹系统框；
                            // 拒绝过但还能再问 → 先说明为什么需要麦克风。
                            if (activity.shouldShowMicRationale()) {
                                showRationale = true
                            } else {
                                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp),
                shape = RoundedCornerShape(16.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (running) {
                        MaterialTheme.colorScheme.surfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    contentColor = if (running) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onPrimary
                    },
                ),
            ) {
                if (running) {
                    StopGlyph(color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    StatusDot(Color.White, 10.dp)
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when {
                        running -> "停止监听"
                        // 主按钮的职责始终是「开始监听 / 停止监听」——
                        // 永久拒绝时也不把它改成设置入口，那另有出处（下面的警告行）。
                        permission == MicPermissionState.NeedsRequest -> "授予麦克风权限"
                        else -> "开始监听"
                    },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }

            // 回放：和监听按钮并排。
            //
            // 只在监听中才有意义（没录到东西可放）。
            // 扬声器模式也能用——回放播的是**已经录下的**声音，
            // 不会形成正反馈啸叫（实时返听才有那个问题）。
            if (running) {
                Button(
                    onClick = {
                        // 状态判断交给引擎——UI 看到的 replaying 可能滞后一帧，
                        // 拿它来决定"开始还是停止"会点不动。
                        when (engine.toggleReplay()) {
                            ReplayAction.STARTED -> replayHint = null
                            ReplayAction.STOPPED -> replayHint = null
                            ReplayAction.FAILED -> replayHint = "还没录到声音，稍等一下再试"
                        }
                    },
                    modifier = Modifier
                        .width(84.dp)
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (replaying) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (replaying) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    ),
                ) {
                    Text(
                        text = if (replaying) "■ 停止" else "▶ 回放",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }

            // ---------------- AI 对话 ----------------
            //
            // 只有 AI 版有（主版的 rememberAiEntry 返回 null）。
            //
            // 放监测页而不是只放在「对话」页，是因为**这两件事要一起看**：
            // 一边说话一边看自己的音高曲线，训练才有意义。
            // 这个按钮只管开关会话，**不显示对话内容** ——
            // 监测页上要的是曲线，不是聊天记录。
            if (aiEntry != null) {
                val aiUi by aiEntry.uiState.collectAsState()
                // 图标 + 文字合成**一个**点击区（54×50 dp），不再用
                // 54 dp 高的 IconButton 把文字挤到下面：
                // 以前 IconButton 的 54 dp 盒子（图标 24 dp 居中，上下各
                // 空 15 dp）+ 没写 lineHeight 继承的 24 sp 行高，
                // 图标到文字之间空了 26 dp，还把整条控制条撑高 24 dp，
                // 顺带把「开始监听」按钮在 Row 里挤得上下都不对齐。
                //
                // 现在：图标 24 + 间距 2 + 文字行高 16 + 上下各 4 = 50 dp。
                // 图标是自绘的 Canvas，没有 contentDescription 的话
                // TalkBack 读不出来 —— 补一句人话。
                val label = if (aiUi.active) "结束 AI 对话" else "开始 AI 对话"
                Column(
                    modifier = Modifier
                        .width(54.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = { aiEntry.onToggle() })
                        .semantics {
                            contentDescription = label
                            role = androidx.compose.ui.semantics.Role.Button
                        }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        if (aiUi.active) {
                            StopGlyph(color = MaterialTheme.colorScheme.primary)
                        } else {
                            MicGlyph(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    // 状态只有一行小字（12 sp / 行高 16 sp）——
                    // 用户要的是「连上了没」，不是一整块聊天面板。
                    // 空闲时文案是「AI对话」（按钮的名字），接通后显示状态。
                    Text(
                        text = aiUi.statusText,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }

        // ---------------- AI 的错误 / 提示 ----------------
        //
        // 以前这些在「对话」页的错误条里。现在没有那个页面了，
        // 错误必须出现在**用得着的地方** —— 用户点了 AI 按钮却什么反应都没有，
        // 会以为手机坏了。
        if (aiEntry != null) {
            val aiUi by aiEntry.uiState.collectAsState()
            aiUi.error?.let {
                Text(
                    text = it,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            aiUi.notice?.let {
                Text(
                    text = it,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ---------------- 永久拒绝时的出路 ----------------
        //
        // 不能只把主按钮变灰装死——用户必须知道去哪儿开权限，
        // 所以这里给一行警告 + 一个显眼的入口。
        if (permission == MicPermissionState.PermanentlyDenied) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.errorContainer,
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "麦克风权限已被拒绝，系统不会再弹申请框。" +
                        "请到系统设置里手动开启。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        permissionHint = "正在打开系统设置，请在「权限 → 麦克风」里打开。"
                        openAppSettings(context)
                    },
                    // 无障碍：点击区不小于 48 dp
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = "去系统设置",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }

        permissionHint?.let {
            Text(
                text = it,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        replayHint?.let {
            Text(
                text = it,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // 返听通道启用失败：采集和分析**还在正常跑**，
        // 只是没有返听。必须显示出来，否则用户完全不知道耳机没接上。
        monitorWarning?.let {
            Text(
                text = it,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // 回放的**异步**失败（快照拷贝失败等）：
        // 回放准备在后台线程做，失败只能由引擎发过来。
        replayError?.let {
            Text(
                text = it,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }

        (status as? EngineStatus.Error)?.let { err ->
            Text(
                text = err.message,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }

    // 拒绝过一次、还能再问时：先在 App 里说明为什么要麦克风，再弹系统框。
    // 知道为什么的用户更可能给权限。
    if (showRationale) {
        AlertDialog(
            onDismissRequest = { showRationale = false },
            title = { Text("为什么需要麦克风") },
            text = {
                Text(
                    text = "PinkVoice 用麦克风实时分析你的音高和共振峰，" +
                        "并把声音返听给你，让你边唱边听。" +
                        "音频只在本机内存里流转，不落盘、不上传。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRationale = false
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("继续")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showRationale = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("取消")
                }
            },
        )
    }
}
