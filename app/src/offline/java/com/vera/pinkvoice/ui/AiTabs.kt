package com.vera.pinkvoice.ui

import androidx.compose.runtime.Composable
import com.vera.pinkvoice.audio.VoiceEngine

/**
 * 主版没有 AI 对话页。
 *
 * 这个文件在 `src/offline` 里，和 `src/ai` 里的同名函数互斥：
 * Gradle 按 flavor 只编译其中一个。主版因此**完全不包含** AI 的网络、
 * 识别、TTS 代码，也不会多出「对话」标签。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun rememberAiTabs(engine: VoiceEngine): List<AppTabSpec> = emptyList()
