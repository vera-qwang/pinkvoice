package com.vera.pinkvoice.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.vera.pinkvoice.ai.AiConversationController
import com.vera.pinkvoice.ai.chat.ChatMessage
import com.vera.pinkvoice.ai.chat.ChatPhase
import com.vera.pinkvoice.ai.chat.ChatRole
import com.vera.pinkvoice.ai.chat.ChatState
import com.vera.pinkvoice.ai.settings.MicWhileAiSpeaks
import com.vera.pinkvoice.ai.prompt.PitchSummary
import kotlinx.coroutines.delay

/**
 * 语音对话页。
 *
 * 交互是**连续会话**：点一下麦克风连上百炼，说话，AI 直接用声音回你，
 * 随时可以插话打断。麦克风再点一下就结束会话。
 *
 * 这一页自己管理麦克风（根页面在 AI 页隐藏了全局 ControlBar）。
 */
@Composable
fun AiChatScreen(
    controller: AiConversationController,
    state: ChatState,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = activity as? LifecycleOwner

    DisposableEffect(controller) {
        controller.setChatVisible(true)
        onDispose { controller.setChatVisible(false) }
    }

    // ---------------- 麦克风权限 ----------------
    var permissionState by remember {
        mutableStateOf(
            MicPermission.decide(
                granted = context.hasMicPermission(),
                rationale = activity.shouldShowMicRationale(),
            ),
        )
    }
    var permissionHint by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionState = MicPermission.decide(
            granted = granted,
            rationale = activity.shouldShowMicRationale(),
            requestDenied = !granted,
            previous = permissionState,
        )
        if (granted) {
            permissionHint = null
            controller.toggleSession()
        } else {
            permissionHint = if (permissionState == MicPermissionState.PermanentlyDenied) {
                "系统不会再弹出麦克风申请框了，请到系统设置里手动开启。"
            } else {
                "没有麦克风权限，无法开始说话。"
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> controller.setChatVisible(true)
                Lifecycle.Event.ON_STOP -> controller.setChatVisible(false)
                Lifecycle.Event.ON_RESUME -> {
                    val next = MicPermission.decide(
                        granted = context.hasMicPermission(),
                        rationale = activity.shouldShowMicRationale(),
                        previous = permissionState,
                    )
                    permissionState = next
                    if (next == MicPermissionState.Granted) permissionHint = null
                }
                else -> Unit
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    // 顶部实时音高（会话进行中才刷新）。
    var livePitch by remember { mutableStateOf<PitchSummary?>(null) }
    LaunchedEffect(state.phase) {
        if (state.phase == ChatPhase.Live) {
            while (true) {
                livePitch = controller.livePitch()
                controller.tickLocalVad()
                delay(100)
            }
        } else {
            livePitch = null
        }
    }

    // ---------------- 文字兜底 ----------------
    var keyboardOpen by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }

    // ---------------- 滚动 ----------------
    val listState = rememberLazyListState()
    val lastMessage = state.messages.lastOrNull()
    val typing = state.aiSpeaking &&
        (lastMessage == null || lastMessage.role != ChatRole.ASSISTANT || lastMessage.complete)
    // 「还在说」的用户气泡现在就在轮次里（消息列表的一部分），
    // 不再单独画一个 —— 单���画会跟用户气泡分裂成两个位置，
    // 看起来又是一次「顺序不对」。
    val extraItems = if (typing) 1 else 0
    LaunchedEffect(
        state.messages.size,
        state.messages.lastOrNull()?.content,
        state.phase,
    ) {
        val total = state.messages.size + extraItems
        if (total > 0) {
            listState.scrollToItem(total - 1)
        }
    }

    // ---------------- 提示自动消失 ----------------
    LaunchedEffect(state.notice) {
        if (state.notice != null) {
            delay(4000)
            controller.clearNotice()
        }
    }

    fun requestToggle() {
        when (permissionState) {
            MicPermissionState.Granted -> controller.toggleSession()
            MicPermissionState.NeedsRequest -> {
                permissionHint = null
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            MicPermissionState.PermanentlyDenied -> {
                permissionHint = "系统不会再弹出麦克风申请框了，请到系统设置里手动开启。"
            }
        }
    }

    val inCall = state.phase == ChatPhase.Live
    val connecting = state.phase == ChatPhase.Connecting
    val aiSpeaking = state.aiSpeaking
    // 暂停上传时要说清楚：不然用户以为麦克风坏了。
    val micPausedWhileAi =
        aiSpeaking && state.settings.micWhileAiSpeaks == MicWhileAiSpeaks.PAUSE
    val monitoring by controller.monitoring.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // ---------------- 顶部：音高 + 设置 ----------------
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PitchChip(state = state, livePitch = livePitch)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("AI 设置", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // ---------------- 对话列表 ----------------
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 2.dp),
        ) {
            // key 用「轮次 id + 角色」，不能用下标 ——
            // 气泡会在中间插入（用户完整转写晚于 AI 回复才到），
            // 下标做 key 会让 Compose 复用错状态（滚动/动画错位）。
            items(
                items = state.messages,
                key = { message -> message.turnId?.let { "$it:${message.role}" } ?: message.role.wire },
            ) { message ->
                MessageBubble(message = message)
            }
            if (typing) {
                item(key = "typing") {
                    TypingRow()
                }
            }
        }

        // ---------------- 错误 / 提示 ----------------
        state.error?.let { error ->
            ErrorBanner(
                message = error,
                onSettings = onSettings,
            )
        }
        state.notice?.let {
            Text(
                text = it,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        permissionHint?.let {
            Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
        }

        // ---------------- 麦克风权限 ----------------
        if (permissionState != MicPermissionState.Granted) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "语音对话需要麦克风权限。",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        if (permissionState == MicPermissionState.PermanentlyDenied) {
                            openAppSettings(context)
                        } else {
                            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = if (permissionState == MicPermissionState.PermanentlyDenied) {
                            "去系统设置"
                        } else {
                            "允许"
                        },
                        fontSize = 12.sp,
                    )
                }
            }
        }

        // ---------------- 状态行 ----------------
        StatusRow(
            state = state,
            monitoring = monitoring,
            onStopMonitoring = { controller.stopMonitoring() },
        )

        // ---------------- 底部控制 ----------------
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = { requestToggle() },
                modifier = Modifier.size(64.dp),
                shape = CircleShape,
                contentPadding = PaddingValues(0.dp),
                enabled = !connecting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (inCall) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    contentColor = if (inCall) {
                        MaterialTheme.colorScheme.onSecondary
                    } else {
                        MaterialTheme.colorScheme.onPrimary
                    },
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                if (inCall) {
                    Box(
                        Modifier
                            .size(18.dp)
                            .background(MaterialTheme.colorScheme.onSecondary, RoundedCornerShape(4.dp)),
                    )
                } else {
                    MicGlyph(tint = MaterialTheme.colorScheme.onPrimary)
                }
            }

            Column(Modifier.weight(1f)) {
                Text(
                    text = when {
                        connecting -> "正在连接…"
                        aiSpeaking -> "AI 在说话…"
                        // 接通到它开口之间有 1–2 秒空白 —— 得让人知道它要说话了。
                        state.greetingPending -> "AI 正在打招呼…"
                        inCall -> "正在通话 · 随时可以说"
                        else -> "点麦克风开始说话"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = when {
                        connecting -> "正在建立实时会话…"
                        // 暂停上传时要说清楚 —— 不然用户会以为麦克风坏了。
                        aiSpeaking && micPausedWhileAi ->
                            "麦克风暂时不传，免得它听见自己"
                        aiSpeaking -> "它说完你就说"
                        state.greetingPending -> "它先说第一句，然后你再说"
                        inCall -> "AI 会直接用声音回你"
                        keyboardOpen -> "也可以直接打字"
                        else -> "连上百炼的实时语音模型 · 音高参考可在设置里关闭"
                    },
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            TextButton(
                onClick = { keyboardOpen = !keyboardOpen },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(if (keyboardOpen) "收起键盘" else "键盘", fontSize = 12.sp)
            }
        }

        if (keyboardOpen) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("输入文字…", fontSize = 13.sp) },
                    maxLines = 4,
                    enabled = inCall,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (text.isNotBlank() && inCall) {
                                controller.sendText(text)
                                text = ""
                            }
                        },
                    ),
                )
                Button(
                    onClick = {
                        if (text.isNotBlank() && inCall) {
                            controller.sendText(text)
                            text = ""
                        }
                    },
                    enabled = text.isNotBlank() && inCall,
                    modifier = Modifier.heightIn(min = 52.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("发送", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun PitchChip(state: ChatState, livePitch: PitchSummary?) {
    val palette = LocalVoicePalette.current
    val pitch = livePitch ?: state.pitch
    val inCall = state.phase == ChatPhase.Live
    val text = when {
        !state.settings.includePitch -> "音高参考已关闭"
        inCall && pitch?.hasPitch == true -> "正在听 · ${pitch.displayText} · ${pitch.bandLabel}"
        pitch == null -> "还没有音高数据"
        !pitch.hasPitch -> "本轮没有稳定音高"
        else -> "${pitch.displayText} · ${pitch.bandLabel}"
    }
    val dotColor = when {
        !state.settings.includePitch -> MaterialTheme.colorScheme.outline
        pitch?.hasPitch != true -> MaterialTheme.colorScheme.outline
        (pitch?.avgHz ?: 0f) > BandBoundaryHz -> palette.trace
        else -> palette.primaryInk
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusDot(dotColor, 8.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                text = text,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val isUser = message.role == ChatRole.USER
    val bubbleColor = if (isUser) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = if (isUser) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (isUser) 16.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 16.dp,
                    ),
                )
                .background(bubbleColor)
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(
                text = message.content,
                fontSize = 14.sp,
                color = textColor,
            )
        }
    }
}

/** 用户正在说的内容（实时转写，还在变）。 */
@Composable
private fun PartialBubble(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(text = text, fontSize = 14.sp, color = MaterialTheme.colorScheme.onPrimary)
        }
    }
}

@Composable
private fun TypingRow() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = "AI 在说话…",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusRow(
    state: ChatState,
    monitoring: Boolean,
    onStopMonitoring: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when (state.phase) {
                ChatPhase.Connecting -> "正在连接百炼…"
                ChatPhase.Live -> state.usageSeconds?.let {
                    "通话中 · 已计费 ${"%.0f".format(it)} 秒"
                } ?: "通话中"
                ChatPhase.Idle -> "点麦克风开始说话"
            },
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (state.phase == ChatPhase.Idle && monitoring) {
            TextButton(
                onClick = onStopMonitoring,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text("停止监测", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ErrorBanner(
    message: String,
    onSettings: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = message,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onSettings,
            modifier = Modifier.heightIn(min = 44.dp),
        ) {
            Text("设置", fontSize = 12.sp, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

/** 手画的麦克风图标，不引 material-icons-extended。 */
@Composable
private fun MicGlyph(tint: Color) {
    Canvas(Modifier.size(24.dp)) {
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
