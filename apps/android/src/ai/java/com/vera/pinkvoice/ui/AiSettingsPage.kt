package com.vera.pinkvoice.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vera.pinkvoice.ai.AiConversationController
import com.vera.pinkvoice.ai.settings.AiLanguage
import com.vera.pinkvoice.ai.settings.BailianRegion
import com.vera.pinkvoice.ai.settings.EntryModels
import com.vera.pinkvoice.ai.settings.MicWhileAiSpeaks
import com.vera.pinkvoice.ai.settings.SilenceWait
import com.vera.pinkvoice.ai.settings.TurnMode
import com.vera.pinkvoice.ai.settings.Voices

/**
 * AI 设置的**内容**（设置面板里那个折叠分组的展开部分）。
 *
 * 它**就地铺开**在设置面板里，不是另一个页面 ——
 * 所以这里没有标题行，也没有自己的滚动容器
 * （滚动是外层设置面板在管；同方向嵌套滚动会被量成无限高度，直接崩）。
 *
 * 这里刻意把**最终的 WebSocket 地址**显示出来：用户能确认会连到哪。
 *
 * ## 编辑状态存在草稿里
 *
 * 字段的当前值在 [AiSettingsDraft] 里，不在本内容的 `remember` 里 ——
 * 收起/展开会让内容离开组合，草稿留在内容里就丢了
 * （见 [AiSettingsDraft] 的说明）。
 */
@Composable
fun AiSettingsContent(
    controller: AiConversationController,
    draft: AiSettingsDraft,
    modifier: Modifier = Modifier,
) {
    val palette = LocalVoicePalette.current

    // 已经配好了吗？——决定要不要先讲「开始前请了解」。
    //
    // 看的是**已保存**的值，不是草稿：填了没保存的还不算数。
    val saved by controller.state.collectAsState()
    val configured = saved.settings.isConfigured

    var showKey by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    fun validate(): String? {
        if (draft.customEndpoint.isBlank() && draft.workspaceId.isBlank()) {
            return "业务空间 ID 不能为空。"
        }
        if (draft.customEndpoint.isBlank() && draft.workspaceId.any { it == ' ' || it == '/' }) {
            return "业务空间 ID 里不能有空格或斜杠。"
        }
        if (draft.customEndpoint.isNotBlank() &&
            !draft.customEndpoint.startsWith("wss://") &&
            !draft.customEndpoint.startsWith("ws://")
        ) {
            return "自定义地址要以 ws:// 或 wss:// 开头。"
        }
        if (draft.apiKey.isBlank()) return "API Key 不能为空。"
        if (draft.apiKey.any { it < ' ' }) return "API Key 里不能有换行或控制字符。"
        if (draft.entryModel.isBlank()) return "模型不能为空。"
        if (draft.voice.isBlank()) return "音色不能为空。"
        return null
    }

    val preview = draft.toSettings().endpoint

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!configured) {
            // ---------------- 开始前请了解 ----------------
            //
            // 只在**还没配好**的时候讲一遍 —— 配过的人不用每次进来都读一遍。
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
                        text = "AI 版需要联网。你的语音会直接发给你配置的百炼服务 —— " +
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
                        text = "实时会话按接通时长计费（qwen-audio-3.1-live 为 0.00333 元/秒）。" +
                            "不用时记得点麦克风断开。费用由百炼按用量收取。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        SettingsGroup("百炼接入")
        OutlinedTextField(
            value = draft.workspaceId,
            onValueChange = {
                draft.workspaceId = it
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
                    selected = draft.region == r,
                    onClick = {
                        draft.region = r
                        testResult = null
                    },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = BailianRegion.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                        // 描边档的粉只有 3.9:1，当底色字看不清。
                        activeContainerColor = MaterialTheme.colorScheme.secondary,
                        activeContentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                ) {
                    Text(r.label, fontSize = 12.sp)
                }
            }
        }

        OutlinedTextField(
            value = draft.apiKey,
            onValueChange = {
                draft.apiKey = it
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
                    draft.apiKey = ""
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
            value = draft.customEndpoint,
            onValueChange = {
                draft.customEndpoint = it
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
        // **一个模型就够**。
        //
        // 以前这里有两个输入框：「服务入口模型」（URL 里的 `?model=`）
        // 和「前台语音模型」（`session.update` 里的 `session.model`）。
        // 但后者**只在 live 端点下才发得出去** —— 默认的 realtime 端点
        // 根本不用这个字段，填了也是白填。
        //
        // 而且留两个还有个坑：把入口模型切成 live 时前台模型**不会跟着变**，
        // 于是给 live 端点发了个它不认的模型名。
        //
        // 现在前台模型由入口模型**推出来**（见 `AiSettings.frontModel`），
        // 这里只让用户挑入口模型 —— 而且是**下拉**，不是手打：
        // 模型名打错一个字母服务端就拒，报错还看不出是名字打错了。
        var modelMenuOpen by remember { mutableStateOf(false) }
        val modelOptions = EntryModels.ALL
        Box {
            OutlinedTextField(
                value = "${EntryModels.labelOf(draft.entryModel)}（${draft.entryModel}）",
                onValueChange = {},
                readOnly = true,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("模型", fontSize = 12.sp) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                trailingIcon = {
                    TextButton(onClick = { modelMenuOpen = true }) {
                        Text("选择", fontSize = 11.sp)
                    }
                },
            )
            DropdownMenu(
                expanded = modelMenuOpen,
                onDismissRequest = { modelMenuOpen = false },
            ) {
                modelOptions.forEach { option ->
                    DropdownMenuItem(
                        text = { Text("${option.label}（${option.id}）", fontSize = 12.sp) },
                        onClick = {
                            draft.entryModel = option.id
                            modelMenuOpen = false
                            testResult = null
                        },
                    )
                }
            }
        }
        Text(
            text = modelOptions.firstOrNull { it.id == draft.entryModel }?.note
                ?: "不在列表里的模型名请用「自定义接入地址」。",
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 音色用下拉：live 和 realtime 的音色名完全不通用，
        // 写错的话服务端会拒掉整个 session.update（连不上）。
        var voiceMenuOpen by remember { mutableStateOf(false) }
        val voiceOptions = remember(draft.entryModel) { Voices.forEntry(draft.entryModel) }
        Box {
            OutlinedTextField(
                value = voiceOptions.firstOrNull { it.id == draft.voice }?.let {
                    "${it.label}（${it.id}）"
                } ?: draft.voice,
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
                            draft.voice = option.id
                            voiceMenuOpen = false
                            testResult = null
                        },
                    )
                }
            }
        }
        Text(
            text = if (draft.entryModel.contains("live")) {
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
                    selected = draft.turnMode == m,
                    onClick = { draft.turnMode = m },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = TurnMode.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                        // 描边档的粉只有 3.9:1，当底色字看不清。
                        activeContainerColor = MaterialTheme.colorScheme.secondary,
                        activeContentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                ) {
                    Text(m.label, fontSize = 11.sp)
                }
            }
        }
        Text(
            text = draft.turnMode.description,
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
                    selected = draft.micWhileAiSpeaks == m,
                    onClick = { draft.micWhileAiSpeaks = m },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = MicWhileAiSpeaks.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                        // 描边档的粉只有 3.9:1，当底色字看不清。
                        activeContainerColor = MaterialTheme.colorScheme.secondary,
                        activeContentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                ) {
                    Text(m.label, fontSize = 11.sp)
                }
            }
        }
        Text(
            text = draft.micWhileAiSpeaks.description,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (draft.turnMode == TurnMode.SERVER_VAD) {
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
                        selected = draft.silenceWait == w,
                        onClick = { draft.silenceWait = w },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = SilenceWait.entries.size,
                        ),
                        colors = SegmentedButtonDefaults.colors(
                            // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                            // 描边档的粉只有 3.9:1，当底色字看不清。
                            activeContainerColor = MaterialTheme.colorScheme.secondary,
                            activeContentColor = MaterialTheme.colorScheme.onSecondary,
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
                        controller.testConnection(draft.toSettings()) { result ->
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
                        val saved2 = draft.toSettings()
                        controller.saveSettings(saved2)
                        // 草稿对齐到**存下去**的值（trim 过的），下次进来看到的就是它。
                        draft.load(saved2)
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
                // 品牌浅粉配深墨蓝字（7.9:1）——
                // 描边档的粉当底色只有 3.9:1，字看不清。
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
            ) {
                Text("保存", fontSize = 13.sp)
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
        TextButton(
            onClick = { controller.clearConversation() },
            modifier = Modifier.heightIn(min = 40.dp),
        ) {
            Text("清空对话", fontSize = 12.sp)
        }
        SwitchRow(
            title = "AI 先开口",
            description = "接通后 AI 会先打个招呼，问你今天想聊点什么；" +
                "不想它先说话就关掉，改成等你先开口。",
            checked = draft.greetingEnabled,
            onCheckedChange = { draft.greetingEnabled = it },
        )
        SwitchRow(
            title = "音高参考",
            description = "把上一轮的音高/音域摘要附在系统提示里，AI 可以顺带提一句。",
            checked = draft.includePitch,
            onCheckedChange = { draft.includePitch = it },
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
                    selected = draft.language == lang,
                    onClick = { draft.language = lang },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = AiLanguage.entries.size,
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        // 选中态用**品牌浅粉**配深墨蓝字（7.9:1）——
                        // 描边档的粉只有 3.9:1，当底色字看不清。
                        activeContainerColor = MaterialTheme.colorScheme.secondary,
                        activeContentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                ) {
                    Text(lang.label, fontSize = 12.sp)
                }
            }
        }

        SettingsGroup("隐私")
        Text(
            text = "本 App 不把练习音频写入磁盘，也不上传到自己的服务器。" +
                "接通会话时，麦克风音频会持续发给你上面填的百炼服务；" +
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
        if (!configured) {
            Text(
                text = "填好之后点「保存」，回到监测页就能用它说话了。",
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
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            // 打开时是**品牌浅粉的轨道 + 白色圆钮**。
            //
            // 钮用白色而不是深墨蓝 —— 深墨蓝在粉底上看着像个黑疙瘩
            // （用户反馈过）。白钮在粉色上最清爽，也和 iOS 的开关一个样。
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = MaterialTheme.colorScheme.secondary,
                checkedBorderColor = MaterialTheme.colorScheme.secondary,
                uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                uncheckedBorderColor = MaterialTheme.colorScheme.outline,
            ),
        )
    }
}
