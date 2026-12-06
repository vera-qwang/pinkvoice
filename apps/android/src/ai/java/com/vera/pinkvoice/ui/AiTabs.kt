package com.vera.pinkvoice.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.vera.pinkvoice.ai.AiConversationController
import com.vera.pinkvoice.audio.VoiceEngine

/**
 * AI 版：返回 AI 对话入口。
 *
 * controller 在这里创建并 remember 住 —— 监测页的「AI 对话」按钮
 * 和「AI 设置」页共用同一个实例。
 */
@Composable
fun rememberAiEntry(engine: VoiceEngine): AiEntry? {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) { context.findActivity() as? LifecycleOwner }
    val controller = remember(engine, context) {
        AiConversationController(context, engine)
    }

    // App 退到后台：停识别/TTS、取消在途请求。
    // 放在根页面这一层（不是设置页），这样从别的 tab 切后台也能收到。
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                controller.onAppStopped()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            controller.close()
        }
    }

    return remember(controller) {
        AiEntry(
            uiState = controller.uiState,
            onToggle = { controller.toggleSession() },
            settingsSlot = { onOpen -> AiSettingsEntry(onOpen) },
            settingsContent = { onDone ->
                AiSettingsScreen(
                    controller = controller,
                    initial = controller.state.value.settings,
                    canGoBack = controller.state.value.settings.isConfigured,
                    onDone = onDone,
                )
            },
        )
    }
}

/**
 * 设置面板里的「AI 对话」入口。
 *
 * 一行可点的条目：点它打开 AI 设置页。
 *
 * 为什么在设置面板里而不是监测页上另放一个按钮 ——
 * **所有设置都在同一个地方**才找得到。AI 版的用户要改音色、轮次、
 * 「AI 说话时麦克风」，跟改降噪、回放窗口是同一类事。
 */
@Composable
private fun AiSettingsEntry(onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(14.dp),
            )
            .clickable { onOpen() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "AI 对话设置",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { contentDescription = "打开 AI 对话设置" },
        )
        Text(
            text = "›",
            fontSize = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
