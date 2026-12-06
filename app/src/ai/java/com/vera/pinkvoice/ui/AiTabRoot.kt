package com.vera.pinkvoice.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.vera.pinkvoice.ai.AiConversationController

/**
 * AI 页的根：在「对话」和「AI 设置」之间切换。
 *
 * 还没配置好（地址/模型无效）时强制显示设置页；配置好后默认回到对话页。
 */
@Composable
fun AiTabRoot(controller: AiConversationController) {
    val state by controller.state.collectAsState()
    var settingsOpen by remember { mutableStateOf(false) }

    val mustConfigure = !state.settings.isConfigured
    if (mustConfigure || settingsOpen) {
        AiSettingsScreen(
            controller = controller,
            initial = state.settings,
            canGoBack = state.settings.isConfigured,
            onDone = { settingsOpen = false },
        )
    } else {
        AiChatScreen(
            controller = controller,
            state = state,
            onSettings = { settingsOpen = true },
        )
    }
}
