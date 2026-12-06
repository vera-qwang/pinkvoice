import Foundation
import PinkVoiceKit

/// 百炼实时语音（Qwen-Audio）的 WebSocket 客户端（iOS 版）。
///
/// ## 和 Android 版的关系
///
/// **协议完全共用**（在 `PinkVoiceAI` 这个 framework 里）：
/// 发什么事件、怎么降级重试、服务端事件怎么映射成回调 ——
/// 全是 `QwenSession` 干的，两端是同一份实现。
///
/// 这里只做两件事：
/// 1. **传输**：`URLSessionWebSocketTask`（系统自带，不需要第三方库）；
/// 2. **把系统回调翻译成协议回调**。
///
/// 所以 iOS 和 Android 的 AI 行为**必然一致** ——
/// 不是「照着写一遍」，是「同一份代码」。
///
/// ## 为什么用 `URLSessionWebSocketTask`
///
/// - 系统自带，**不引入第三方依赖**；
/// - 支持自定义请求头（`Authorization: Bearer ...`）——
///   百炼的鉴权就靠这个。
final class QwenRealtimeClient {

    /// 协议方言（由端点 URL 决定）。
    private let flavor: QwenFlavor

    /// 会话地址。
    private let endpoint: String

    /// API Key（以 `Authorization: Bearer` 头发送）。
    private let apiKey: String

    /// 事件回调。
    ///
    /// **弱引用** —— `AiConversationController` 持有本对象，
    /// 本对象再强引用它就是一个环（controller → client → controller），
    /// 两边都释放不掉。
    ///
    /// 改成 weak 之后：controller 释放时 client 跟着走，
    /// 回调自然停（`listener?` 是 nil）。
    private weak var listener: QwenRealtimeListener?

    /// WebSocket 任务。
    private var task: URLSessionWebSocketTask?

    /// 会话 URL。
    private var url: URL?

    /// 共享的会话状态机（协议）。
    private var session: QwenSession?

    /// 构造。
    init(endpoint: String, apiKey: String, listener: QwenRealtimeListener) {
        self.endpoint = endpoint
        self.apiKey = apiKey
        self.listener = listener
        // 「/live」是 live 端点，其余按 realtime 处理。
        //
        // 注意：Kotlin 的枚举 `LIVE` / `REALTIME` 在 Swift 侧是
        // `QwenFlavor.live` / `QwenFlavor.realtime`（首字母小写）。
        self.flavor = endpoint.contains("/live") ? QwenFlavor.live : QwenFlavor.realtime
    }

    /// 连上服务端。
    func connect() {
        guard let url = URL(string: endpoint) else {
            // 错误也走协议事件 —— 回调只有一个入口（handle(event:），
            // 平台侧 switch 起来才不用到处找「哪儿报错了」。
            listener?.handle(event: QwenSessionEvent.Error(message: "服务地址不合法：\(endpoint)"))
            return
        }
        self.url = url

        var request = URLRequest(url: url)
        if !apiKey.isEmpty {
            request.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
        }

        let session = URLSession(configuration: .default)
        let task = session.webSocketTask(with: request)
        self.task = task

        // 建共享会话（协议）。
        self.session = QwenSession(
            flavor: flavor,
            transport: transport,
            listener: listenerAdapter
        )

        task.resume()
        listener?.onOpen()
        receiveNext()
    }

    /// 收下一条消息（收到一条就接着收下一条 —— 这是 WebSocket 的用法）。
    private func receiveNext() {
        task?.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let message):
                switch message {
                case .string(let text):
                    self.session?.onMessage(raw: text)
                case .data(let data):
                    if let text = String(data: data, encoding: .utf8) {
                        self.session?.onMessage(raw: text)
                    }
                @unknown default:
                    break
                }
                self.receiveNext()
            case .failure(let error):
                self.session?.onTransportError(message: error.localizedDescription)
            }
        }
    }

    /// 配置会话。
    func updateSession(
        frontModel: String,
        voice: String,
        instructions: String,
        turnDetection: [String: Any]?
    ) {
        session?.updateSession(
            frontModel: frontModel,
            voice: voice,
            instructions: instructions,
            turnDetection: turnDetection
        )
    }

    /// 上行一帧音频（16 kHz PCM16 单声道）。
    func appendInputAudio(pcm: [UInt8]) {
        let array = KotlinByteArray(size: Int32(pcm.count))
        for (i, byte) in pcm.enumerated() {
            array.set(index: Int32(i), value: Int8(bitPattern: byte))
        }
        session?.appendInputAudio(pcm: array)
    }

    /// 提交一条旁注（不打断语音）。
    func appendCommentary(content: String) {
        session?.appendCommentary(content: content)
    }

    /// 让 AI 先开口打招呼。
    func requestGreeting(instruction: String) {
        session?.requestGreeting(instruction: instruction)
    }

    /// 结束会话。
    func close() {
        session?.close()
        task?.cancel(with: .normalClosure, reason: nil)
        task = nil
        session = nil
    }

    /// 传输层：把共享会话序列化好的 JSON 发出去。
    private var transport: QwenTransport {
        QwenTransportShim(client: self)
    }

    /// 真正的发送实现。
    fileprivate func sendRaw(text: String) {
        guard let task else { return }
        task.send(.string(text)) { [weak self] error in
            if let error {
                self?.session?.onTransportError(message: error.localizedDescription)
            }
        }
    }

    /// 真正的关闭实现。
    fileprivate func closeRaw() {
        task?.cancel(with: .normalClosure, reason: nil)
        task = nil
    }

    /// 把共享核心的事件转成平台侧的回调。
    private var listenerAdapter: QwenSessionListener {
        QwenSessionListenerAdapter { [weak self] event in
            self?.listener?.handle(event: event)
        }
    }
}

/// 传输层的薄壳（把 Swift 的闭包包装成协议）。
///
/// Kotlin/Native 的接口在 Swift 侧表现为 **protocol** ——
/// Swift 类可以直接 conform，但这里包一层闭包更省事。
private final class QwenTransportShim: QwenTransport {
    private weak var client: QwenRealtimeClient?

    init(client: QwenRealtimeClient) {
        self.client = client
    }

    func send(text: String) {
        client?.sendRaw(text: text)
    }

    func close() {
        client?.closeRaw()
    }
}

/// 共享核心的监听器适配（闭包 → protocol）。
private final class QwenSessionListenerAdapter: QwenSessionListener {
    private let handler: (QwenSessionEvent) -> Void

    init(handler: @escaping (QwenSessionEvent) -> Void) {
        self.handler = handler
    }

    func onEvent(event: QwenSessionEvent) {
        handler(event)
    }
}

/// 事件回调（Swift 侧）。
protocol QwenRealtimeListener: AnyObject {
    /// WebSocket 已连接（还没配置会话）。
    ///
    /// 这是**传输层**的事件（不是协议事件），所以留在平台侧 ——
    /// 共享核心只管协议。
    func onOpen()

    /// 处理一个协议事件。
    func handle(event: QwenSessionEvent)
}
