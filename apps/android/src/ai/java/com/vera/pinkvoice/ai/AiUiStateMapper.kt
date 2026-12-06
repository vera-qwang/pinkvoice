package com.vera.pinkvoice.ai

import com.vera.pinkvoice.ai.chat.ChatPhase
import com.vera.pinkvoice.ui.AiUiState

/**
 * 会话状态 → 监测页上那一行小字。
 *
 * 抽成纯函数是为了能在 JVM 单测里覆盖：
 * 监测页的控件栏在 `src/main`，它只认 [AiUiState]，
 * 具体的措辞是 AI 版的事。
 */
internal fun aiUiState(
    phase: ChatPhase,
    aiSpeaking: Boolean,
    error: String? = null,
    notice: String? = null,
): AiUiState = AiUiState(
    statusText = when (phase) {
        ChatPhase.Idle -> "未连接"
        ChatPhase.Connecting -> "连接中…"
        ChatPhase.Live -> if (aiSpeaking) "AI 在说话…" else "通话中"
    },
    active = phase != ChatPhase.Idle,
    error = error,
    notice = notice,
)
