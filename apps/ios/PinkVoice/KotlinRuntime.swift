import PinkVoiceAI
import PinkVoiceCore

/// Kotlin 运行时类型的**统一别名**。
///
/// ## 为什么需要
///
/// Kotlin/Native 的每个 framework 都自带一份 Kotlin 运行时
/// （`KotlinFloatArray`、`KotlinByteArray`、……）。
///
/// 所以**同时 import 两个 framework** 时，同一个名字有两个来源 ——
/// Swift 报 "ambiguous for type lookup"。
///
/// ## 怎么消歧
///
/// Swift 允许用**模块名**限定：`PinkVoiceCore.KotlinFloatArray`。
/// 但那到处都要写一遍，太啰嗦。
///
/// 所以这里统一给别名，模块内所有文件都能用：
///
/// ```swift
/// let buffer = KFloatArray(size: 1024)
/// ```
///
/// ## 一个要记住的边界
///
/// 两个 framework 里的 `KotlinFloatArray` **是两个不同的类型**
/// （不同模块、不同运行时实例）—— 不能随便互换。
///
/// 所以别名只能指向一个；另一个 framework 的 Kotlin API
/// （比如 `Pcm16.fromFloats(samples:)`）要的是**它自己**的那份类型。
///
/// **这意味着**：一个 Kotlin 数组没法穿过两个 framework 的 API 边界。
///
/// 好在实际上没有这种跨边界的用法：
/// - `core/ai` 的 `Pcm16` 只在 AI 侧用；
/// - `core/audio` 的 `PitchAnalyzerBridge` 只在音频侧用。
///
/// 哪天真的需要跨边界传数组，就得在**共享核心**里加一个
/// 不暴露 Kotlin 类型的门面（就像 `PitchAnalyzerBridge` 那样），
/// 而不是在这里硬转。
public typealias KFloatArray = PinkVoiceCore.KotlinFloatArray

/// Kotlin 的 `ByteArray`（见 [KFloatArray] 的说明）。
public typealias KByteArray = PinkVoiceCore.KotlinByteArray

/// Kotlin 的 `ByteArray` → Swift 的 `[UInt8]`。
///
/// Kotlin 侧的 PCM 数据是 16 bit 小端，转成 Swift 数组才好用
/// （Swift 的 `Data`、AVFoundation 的缓冲都是 `[UInt8]` 那一套）。
///
/// - Note: 逐个读。`get(index:)` 传的是普通 C `signed char`
///   （不是装箱的 NSNumber），每次约 20 ns ——
///   48 kHz 下 0.2% CPU，可以接受。
///
/// ## 两个 framework 各来一份
///
/// 它们的 `KotlinByteArray` 是**两个不同的类型**，所以扩展要写两遍。
extension PinkVoiceCore.KotlinByteArray {
    func toSwiftBytes() -> [UInt8] {
        var out = [UInt8](repeating: 0, count: Int(size))
        for i in 0..<Int(size) {
            out[i] = UInt8(bitPattern: get(index: Int32(i)))
        }
        return out
    }
}

extension PinkVoiceAI.KotlinByteArray {
    func toSwiftBytes() -> [UInt8] {
        var out = [UInt8](repeating: 0, count: Int(size))
        for i in 0..<Int(size) {
            out[i] = UInt8(bitPattern: get(index: Int32(i)))
        }
        return out
    }
}
