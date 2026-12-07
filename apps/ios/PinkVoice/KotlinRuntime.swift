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
/// ## 现在的状态
///
/// App 只链接**一个** framework（`PinkVoiceCore`，它 export 了 core/audio），
/// 所以 `KotlinFloatArray` / `KotlinByteArray` 都只有一份，不会歧义。
///
/// 别名保留着是为了**表明意图**：Swift 侧只该用这些数组类型，
/// 而不是散落各处的 `Kotlin*Array` 拼写。
///
/// **别忘了**：Kotlin/Native 的每个 framework 都自带一份 Kotlin 运行时。
/// 同时链接两个会让运行时初始化两次 —— 一启动就 SIGABRT。
/// 详见 `core/ai/build.gradle.kts` 里的说明。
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
extension KotlinByteArray {
    func toSwiftBytes() -> [UInt8] {
        var out = [UInt8](repeating: 0, count: Int(size))
        for i in 0..<Int(size) {
            out[i] = UInt8(bitPattern: get(index: Int32(i)))
        }
        return out
    }
}
