package com.vera.pinkvoice.ui

import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.StateFlow

/**
 * AI 对话在**监测页**上的状态（flavor 无关）。
 *
 * ## 为什么要单独一个类型
 *
 * 主版（`offline` flavor）里没有 AI —— 连 [ChatState] 这个类型都不存在
 * （它在 `src/ai`）。但监测页的控件栏是 `src/main` 的代码，它得知道
 * 「要不要画那个 AI 按钮」。
 *
 * 所以这里定义一个**主版和 AI 版都有**的抽象：
 * - 主版的 `rememberAiEntry` 返回 `null` → 界面不画按钮；
 * - AI 版返回一个实现，状态从 `ChatState` 派生过来。
 *
 * 这样主版**一行 AI 代码都没有**，也不需要知道百炼、音频、WebSocket
 * 这些东西。
 */
data class AiUiState(
    /** 状态文字（未连接 / 连接中… / 通话中 / AI 在说话…）。 */
    val statusText: String,
    /** 对话是否正在进行。 */
    val active: Boolean,
)

/**
 * AI 对话入口。
 *
 * @param uiState 状态。主版拿不到这个（返回 null），AI 版用它订阅。
 * @param onToggle 开关对话（接通 / 挂断）。
 * @param tabContent 「对话」标签页的内容。
 */
class AiEntry(
    val uiState: StateFlow<AiUiState>,
    val onToggle: () -> Unit,
    val tabContent: @Composable () -> Unit,
)
