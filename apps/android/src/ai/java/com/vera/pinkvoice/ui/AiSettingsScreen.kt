package com.vera.pinkvoice.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.ai.AiConversationController
import com.vera.pinkvoice.ai.settings.AiLanguage
import com.vera.pinkvoice.ai.settings.AiSettings
import com.vera.pinkvoice.ai.settings.BailianRegion
import com.vera.pinkvoice.ai.settings.MicWhileAiSpeaks
import com.vera.pinkvoice.ai.settings.SilenceWait
import com.vera.pinkvoice.ai.settings.TurnMode
import com.vera.pinkvoice.ai.settings.Voices

/**
 * AI 设置 / 首次配置。
 *
 * 首次进入、配置不完整时，AI 页会直接显示这里；配置好之后从监测页
 * 右上角的「AI 设置」进来。
 *
 * 这里刻意把**最终的 WebSocket 地址**显示出来：用户能确认会连到哪。
 */
@Composable
fun AiSettingsScreen(
    controller: AiConversationController,
    initial: AiSettings,
    canGoBack: Boolean,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current

    BackHandler(enabled = canGoBack) { onDone() }

    var workspaceId by remember { mutableStateOf(initial.workspaceId) }
    var region by remember { mutableStateOf(initial.region) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var customEndpoint by remember { mutableStateOf(initial.customEndpoint) }
    var entryModel by remember { mutableStateOf(initial.entryModel) }
    var frontModel by remember { mutableStateOf(initial.frontModel) }
    var voice by remember { mutableStateOf(initial.voice) }
    var turnMode by remember { mutableStateOf(initial.turnMode) }
    var silenceWait by remember { mutableStateOf(initial.silenceWait) }
    var micWhileAiSpeaks by remember { mutableStateOf(initial.micWhileAiSpeaks) }
    var includePitch by remember { mutableStateOf(initial.includePitch) }
    var language by remember { mutableStateOf(initial.language) }
    var greetingEnabled by remember { mutableStateOf(initial.greetingEnabled) }
    var showKey by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    fun currentSettings(): AiSettings = AiSettings(
        workspaceId = workspaceId.trim(),
        region = region,
        apiKey = apiKey.trim(),
        customEndpoint = customEndpoint.trim(),
        entryModel = entryModel.trim(),
        frontModel = frontModel.trim(),
        voice = voice.trim(),
        turnMode = turnMode,
        silenceWait = silenceWait,
        micWhileAiSpeaks = micWhileAiSpeaks,
        includePitch = includePitch,
        language = language,
        greetingEnabled = greetingEnabled,
        setupCompleted = true,
    )

    fun validate(): String? {
        if (customEndpoint.isBlank() && workspaceId.isBlank()) return "业务空间 ID 不能为空。"
        if (customEndpoint.isBlank() && workspaceId.any { it == ' ' || it == '/' }) {
            return "业务空间 ID 里不能有空格或斜杠。"
        }
        if (customEndpoint.isNotBlank() &&
            !customEndpoint.startsWith("wss://") &&
            !customEndpoint.startsWith("ws://")
        ) {
            return "自定义地址要以 ws:// 或 wss:// 开头。"
        }
        if (apiKey.isBlank()) return "API Key 不能为空。"
        if (apiKey.any { it < ' ' }) return "API Key 里不能有换行或控制字符。"
        if (entryModel.isBlank()) return "服务入口模型不能为空。"
        if (frontModel.isBlank()) return "前台语音模型不能为空。"
        if (voice.isBlank()) return "音色不能为空。"
        return null
    }

    val preview = currentSettings().endpoint

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 6.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canGoBack) {
                TextButton(
                    onClick = onDone,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("‹ 返回", fontSize = 13.sp)
                }
                Spacer(Modifier.width(2.dp))
            }
            Text(
                text = "AI 设置",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            if (canGoBack) {
                TextButton(
                    onClick = { controller.clearConversation() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("清空对话", fontSize = 12.sp)
                }
            }
        }

        if (!canGoBack) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "开始前请了解",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "AI 版需要联网。你的语音会**直接发给你配置的百炼服务** —— " +
                            "因为模型要真的听到你的声音，才会谈你的音色。" +
                            "本 App 不把音频写入磁盘，也不发到自己的服务器。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "API Key 只保存在本机应用私有目录，AI 版已关闭系统备份；" +
                            "对话只在本次通话期间保留，退出即清空。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "实时会话**按接通时长计费**（qwen-audio-3.1-live 为 0.00333 元/秒）。" +
                            "不用时记得点麦克风断开。费用由百炼按用量收取。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        SettingsGroup("百炼接入")
        OutlinedTextField(
            value = workspaceId,
            onValueChange = {
                workspaceId = it
                testResult = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("业务空间 ID", fontSize = 12.sp) },
            placeholder = { Text("ws-xxxxxxxx", fontSize = 12.sp) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
        )
        Text(
            text = "地域",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            BailianRegion.entries.forEachIndexed { index, r ->
                SegmentedButton(
                    selected = region == r,
                    onClick = {
                        region = r
                        testResult = null
                    },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = BailianRegion.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primary,
                        activeContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(r.label, fontSize = 12.sp)
                }
            }
        }

        OutlinedTextField(
            value = apiKey,
            onValueChange = {
                apiKey = it
                testResult = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("百炼 API Key", fontSize = 12.sp) },
            placeholder = { Text("sk-xxxxxxxx", fontSize = 12.sp) },
            singleLine = true,
            visualTransformation = if (showKey) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                TextButton(
                    onClick = { showKey = !showKey },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (showKey) "隐藏" else "显示", fontSize = 11.sp)
                }
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Key 只存本机，不会上传到别处；root 设备仍可能读到。",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    apiKey = ""
                    controller.clearApiKey()
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("清除 Key", fontSize = 11.sp)
            }
        }

        Text(
            text = "连接地址：${preview ?: "（先填业务空间 ID）"}",
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = customEndpoint,
            onValueChange = {
                customEndpoint = it
                testResult = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("自定义接入地址（可选）", fontSize = 12.sp) },
            placeholder = { Text("wss://…/api-ws/v1/live?model=…", fontSize = 12.sp) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
        )
        Text(
            text = "留空就按业务空间自动拼。填 ws://（不是 wss://）时 API Key 是明文过网的，" +
                "只用来做本地调试。",
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SettingsGroup("模型")
        OutlinedTextField(
            value = entryModel,
            onValueChange = {
                entryModel = it
                testResult = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("服务入口模型", fontSize = 12.sp) },
            placeholder = { Text("qwen-audio-3.1-live", fontSize = 12.sp) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
        )
        Text(
            text = "qwen-audio-3.1-live：双工实时、按秒计费；" +
                "qwen-audio-3.1-realtime-flash：按 token 计费，便宜不少。",
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = frontModel,
            onValueChange = {
                frontModel = it
                testResult = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("前台语音模型", fontSize = 12.sp) },
            placeholder = { Text("qwen-audio-4.0-realtime-preview", fontSize = 12.sp) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
        )
        // 音色用下拉：live 和 realtime 的音色名完全不通用，
        // 写错的话服务端会拒掉整个 session.update（连不上）。
        var voiceMenuOpen by remember { mutableStateOf(false) }
        val voiceOptions = remember(entryModel) { Voices.forEntry(entryModel) }
        Box {
            OutlinedTextField(
                value = voiceOptions.firstOrNull { it.id == voice }?.let {
                    "${it.label}（${it.id}）"
                } ?: voice,
                onValueChange = {},
                readOnly = true,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("音色", fontSize = 12.sp) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                trailingIcon = {
                    TextButton(onClick = { voiceMenuOpen = true }) {
                        Text("选择", fontSize = 11.sp)
                    }
                },
            )
            DropdownMenu(
                expanded = voiceMenuOpen,
                onDismissRequest = { voiceMenuOpen = false },
            ) {
                voiceOptions.forEach { option ->
                    DropdownMenuItem(
                        text = { Text("${option.label}（${option.id}）", fontSize = 12.sp) },
                        onClick = {
                            voice = option.id
                            voiceMenuOpen = false
                            testResult = null
                        },
                    )
                }
            }
        }
        Text(
            text = if (entryModel.contains("live")) {
                "live 端点用云舒、小满、晚风这一套；换 realtime 模型时音色名要换，" +
                    "这里会跟着模型自动换。"
            } else {
                "realtime 端点用龙安浅、古云舒这一套；换回 live 模型时音色名要换，" +
                    "这里会跟着模型自动换。"
            },
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(
            text = "交互模式",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            TurnMode.entries.forEachIndexed { index, m ->
                SegmentedButton(
                    selected = turnMode == m,
                    onClick = { turnMode = m },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = TurnMode.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primary,
                        activeContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(m.label, fontSize = 11.sp)
                }
            }
        }
        Text(
            text = turnMode.description,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "AI 说话时麦克风",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            MicWhileAiSpeaks.entries.forEachIndexed { index, m ->
                SegmentedButton(
                    selected = micWhileAiSpeaks == m,
                    onClick = { micWhileAiSpeaks = m },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = MicWhileAiSpeaks.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primary,
                        activeContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(m.label, fontSize = 11.sp)
                }
            }
        }
        Text(
            text = micWhileAiSpeaks.description,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (turnMode == TurnMode.SERVER_VAD) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "等多久算你说完了",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SilenceWait.entries.forEachIndexed { index, w ->
                    SegmentedButton(
                        selected = silenceWait == w,
                        onClick = { silenceWait = w },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = SilenceWait.entries.size,
                        ),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = MaterialTheme.colorScheme.primary,
                            activeContentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(w.label, fontSize = 11.sp)
                    }
                }
            }
            Text(
                text = "中文说话句子里本来就有换气停顿。等得久一点 AI 就更不会抢话，" +
                    "代价是你说完后它多等这一会儿才回。",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = {
                    val v = validate()
                    if (v != null) {
                        error = v
                    } else {
                        error = null
                        testing = true
                        testResult = null
                        controller.testConnection(currentSettings()) { result ->
                            testing = false
                            testResult = result
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
                enabled = !testing,
            ) {
                Text(if (testing) "测试中…" else "测试连接", fontSize = 13.sp)
            }
            Button(
                onClick = {
                    val v = validate()
                    if (v != null) {
                        error = v
                    } else {
                        error = null
                        controller.saveSettings(currentSettings())
                        onDone()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
            ) {
                Text(if (canGoBack) "保存" else "保存并开始", fontSize = 13.sp)
            }
        }
        Text(
            text = "「测试连接」会真的建立一次实时会话（几秒钟），确认地址、Key 和模型都对。",
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        error?.let {
            Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
        }
        testResult?.let {
            Text(
                text = it,
                fontSize = 11.sp,
                color = if (it.startsWith("连接成功")) {
                    palette.inTune
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
        }

        SettingsGroup("对话")
        SwitchRow(
            title = "AI 先开口",
            description = "接通后 AI 会先打个招呼，问你今天想聊点什么；" +
                "不想它先说话就关掉，改成等你先开口。",
            checked = greetingEnabled,
            onCheckedChange = { greetingEnabled = it },
        )
        SwitchRow(
            title = "音高参考",
            description = "把上一轮的音高/音域摘要附在系统提示里，AI 可以顺带提一句。",
            checked = includePitch,
            onCheckedChange = { includePitch = it },
        )

        Text(
            text = "对话语言",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            AiLanguage.entries.forEachIndexed { index, lang ->
                SegmentedButton(
                    selected = language == lang,
                    onClick = { language = lang },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = AiLanguage.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primary,
                        activeContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(lang.label, fontSize = 12.sp)
                }
            }
        }

        SettingsGroup("隐私")
        Text(
            text = "本 App 不把练习音频写入磁盘，也不上传到自己的服务器。" +
                "接通会话时，麦克风音频会**持续**发给你上面填的百炼服务；" +
                "断开会话就停止发送。对话内容不保存到磁盘，退出 App 即清空。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "API Key 存在应用私有目录，AI 版已关闭系统备份；Key 不会发到除你配置的" +
                "服务以外的任何地方，也不会写进日志。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "AI 可能出错，不构成医疗、心理或语音治疗建议。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(8.dp))
        if (!canGoBack) {
            Text(
                text = "填好之后点「保存并开始」，回到监测页就能用它说话了。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingsGroup(text: String) {
    Text(
        text = text,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = description,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
