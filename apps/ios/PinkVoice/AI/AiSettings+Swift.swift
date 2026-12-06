import Foundation
import PinkVoiceAI

/// [AiSettings] 的 Swift 侧便利方法。
///
/// ## 为什么需要这个
///
/// Kotlin 的 `data class` 的 `copy()` 在 Kotlin 里所有参数都有默认值，
/// 写起来是 `settings.copy(apiKey = "x")`。
///
/// 但 Kotlin/Native 导出到 ObjC/Swift 时，**默认值没了** ——
/// Swift 侧的 `copy` 要求把 13 个参数**全部**写出来。
///
/// 那太啰嗦，而且每次给 `AiSettings` 加字段都会让所有调用点编译不过。
/// 所以这里包一层：只写要改的，其余自动带上。
extension AiSettings {

    /// 复制一份并改指定的字段。
    ///
    /// - Parameters:
    ///   - workspaceId: 业务空间 ID（nil = 不改）
    ///   - apiKey: API Key（nil = 不改）
    ///   - voice: 音色（nil = 不改）
    ///   - entryModel: 入口模型（nil = 不改）
    ///   - frontModel: 前台模型（nil = 不改）
    ///   - greetingEnabled: 是否先打招呼（nil = 不改）
    func updating(
        workspaceId: String? = nil,
        apiKey: String? = nil,
        voice: String? = nil,
        entryModel: String? = nil,
        frontModel: String? = nil,
        greetingEnabled: Bool? = nil
    ) -> AiSettings {
        copy(
            workspaceId: workspaceId ?? self.workspaceId,
            region: region,
            apiKey: apiKey ?? self.apiKey,
            customEndpoint: customEndpoint,
            entryModel: entryModel ?? self.entryModel,
            frontModel: frontModel ?? self.frontModel,
            voice: voice ?? self.voice,
            turnMode: turnMode,
            silenceWait: silenceWait,
            micWhileAiSpeaks: micWhileAiSpeaks,
            includePitch: includePitch,
            language: language,
            greetingEnabled: greetingEnabled ?? self.greetingEnabled,
            setupCompleted: setupCompleted
        )
    }
}
