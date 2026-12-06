package com.vera.pinkvoice.ai.realtime

/**
 * 实时会话的事件（协议层）。
 *
 * ## 为什么做成「一个方法 + 一个事件类型」
 *
 * Kotlin 的接口在 Swift 侧表现为 **protocol**。
 * 如果接口有 11 个方法，Swift 那边就得实现 11 个方法 ——
 * 读起来是一堆样板，而且加一个事件要改两个地方（接口 + 所有实现）。
 *
 * 做成「一个方法 + 密封类事件」之后：
 * - Swift 侧写一个 `switch`，**穷举**所有情况（编译器帮你查漏）；
 * - 加事件只改一处。
 *
 * ## 密封类在 Swift 里长什么样
 *
 * Kotlin 的 `sealed class` → Swift 里的**类继承层次**：
 * ```swift
 * switch event {
 * case let e as QwenSessionEventOutputTranscript: ...
 * case is QwenSessionEventSessionReady: ...
 * default: break
 * }
 * ```
 *
 * Kotlin 的 `object`（单例）→ Swift 里的 `...shared`。
 */
sealed class QwenSessionEvent private constructor() {

    /** 会话已配置好（收到 session.updated），可以开始发音频。 */
    class SessionReady : QwenSessionEvent()

    /** AI 语音的字幕增量。 */
    class OutputTranscript(val delta: String) : QwenSessionEvent()

    /** AI 语音的音频分片（24 kHz PCM16 单声道）。 */
    class OutputAudio(val bytes: ByteArray) : QwenSessionEvent()

    /** AI 这一段音频放完了（麦克风可以恢复了）。 */
    class OutputAudioDone : QwenSessionEvent()

    /** 服务端开始生成一次回复（[responseId] 用来配对轮次）。 */
    class ResponseCreated(val responseId: String) : QwenSessionEvent()

    /** 一次回复彻底结束。 */
    class ResponseDone(val responseId: String?) : QwenSessionEvent()

    /** 检测到用户开始说话。 */
    class SpeechStarted : QwenSessionEvent()

    /** 检测到用户说完。 */
    class SpeechStopped : QwenSessionEvent()

    /** 本次会话已计费时长（秒）。 */
    class Usage(val seconds: Double) : QwenSessionEvent()

    /** 会话结束。 */
    class Closed(val reason: String) : QwenSessionEvent()

    /** 出错。 */
    class Error(val message: String) : QwenSessionEvent()
}

/**
 * 实时会话的回调。
 *
 * 只有一个方法 —— 事件本身带着类型和内容。
 * 平台侧（Android / iOS）各自决定怎么呈现。
 */
interface QwenSessionListener {

    /** 收到一个协议事件。 */
    fun onEvent(event: QwenSessionEvent)
}
