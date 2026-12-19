package com.vera.pinkvoice.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.vera.pinkvoice.ai.AiConversationController
import com.vera.pinkvoice.audio.VoiceEngine

/**
 * AI 版：返回 AI 对话入口。
 *
 * controller 在这里创建并 remember 住 —— 监测页的「AI 对话」按钮
 * 和设置面板里的 AI 分组共用同一个实例。
 */
@Composable
fun rememberAiEntry(engine: VoiceEngine): AiEntry? {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) { context.findActivity() as? LifecycleOwner }
    val controller = remember(engine, context) {
        AiConversationController(context, engine)
    }

    // AI 设置的**草稿**。
    //
    // 放在这里（而不是 AI 设置的内容里）是因为那内容现在是设置面板里的
    // 一个**折叠分组** —— 展开/收起会让内容离开组合，草稿要是留在内容里，
    // 一收起就丢了。详见 [AiSettingsDraft]。
    val draft = remember(controller) { AiSettingsDraft(controller.state.value.settings) }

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
            settingsHeader = { expanded, onToggle ->
                CollapsibleGroupHeader(
                    title = "AI 对话设置",
                    expanded = expanded,
                    onToggle = onToggle,
                )
            },
            settingsContent = {
                AiSettingsContent(controller = controller, draft = draft)
            },
        )
    }
}
