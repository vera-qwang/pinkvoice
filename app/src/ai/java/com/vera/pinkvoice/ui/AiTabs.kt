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
 * controller 在这里创建并 remember 住 —— 监测页的「AI 对话」按钮和
 * 「对话」标签页共用同一个实例：切到 F0 / F1/F2 再切回来，
 * 对话记录不会丢，也不会造出两个连接。
 */
@Composable
fun rememberAiEntry(engine: VoiceEngine): AiEntry? {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) { context.findActivity() as? LifecycleOwner }
    val controller = remember(engine, context) {
        AiConversationController(context, engine)
    }

    // App 退到后台：停识别/TTS、取消在途请求。
    // 放在根页面这一层（不是对话页），这样从别的 tab 切后台也能收到。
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

    // 状态走 [AiConversationController.uiState] —— 那是已经转成
    // flavor 无关的 [AiUiState] 的流，主版的控件栏只需要它。
    return remember(controller) {
        AiEntry(
            uiState = controller.uiState,
            onToggle = { controller.toggleSession() },
            tabContent = { AiTabRoot(controller) },
        )
    }
}
