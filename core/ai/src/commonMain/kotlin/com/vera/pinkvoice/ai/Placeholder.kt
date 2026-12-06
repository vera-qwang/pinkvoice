package com.vera.pinkvoice.ai

/**
 * AI 模块的占位。
 *
 * 真正的内容（协议解析、提示词、状态机）在 Phase 5 从
 * `apps/android/src/ai/` 搬过来 —— 那些代码是手写的 JSON 解析和 SSE 事件
 * 解析，抄一份到 Swift 侧必然漂移，所以要搬进共享核心。
 *
 * 在那之前这里什么都不放：Android 主版不依赖本模块，
 * 「主版不编译 AI 代码」的承诺不受影响。
 */
internal object Placeholder
