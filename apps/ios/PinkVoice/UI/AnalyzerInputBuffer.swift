import Foundation
import PinkVoiceCore

/// 分析用的 Kotlin 数组缓冲（复用，容量只增不减）。
///
/// ## 为什么单独一个类型
///
/// 它在**音频线程**上用（采集回调里），不是 UI 状态。
///
/// 而 `PinkVoiceModel` 是 `@MainActor` 隔离的 —— 在音频线程上调它的方法
/// 编译就报「call to main actor-isolated instance method in a nonisolated context」。
///
/// Swift 5.10 又不允许给存储属性加 `nonisolated`（Swift 6 才有
/// `nonisolated(unsafe)`）—— 所以把这个**跟 @MainActor 无关**的
/// 小状态挪到独立类型里，就不用跟隔离机制较劲了。
///
/// ## 线程安全
///
/// 只在**采集回调**（音频线程）里用，没有别的线程碰它 —— 所以不需要加锁。
///
/// 它被声明成 `@unchecked Sendable` 是为了能挂在 `@MainActor` 的模型上
/// 当成一个 `nonisolated let` 属性（Swift 只允许 `Sendable` 类型的
/// `let` 脱离 actor 隔离）—— 实际上「只有音频线程碰」就是它安全的理由。
final class AnalyzerInputBuffer: @unchecked Sendable {

    /// 复用的数组。
    private var array: KFloatArray?

    /// 拿到（必要时扩容）一个够大的数组。
    func buffer(count: Int) -> KFloatArray {
        if let existing = array, Int(existing.size) >= count {
            return existing
        }
        let created = KFloatArray(size: Int32(count))
        array = created
        return created
    }
}

/// 音频线程上的诊断计数。
///
/// 和 `AnalyzerInputBuffer` 同样的理由：
/// 它在**音频线程**上累加、在音频线程上读，
/// 而 `PinkVoiceModel` 是 `@MainActor` 隔离的 ——
/// 把这份计数放在独立类型里，就不用跟隔离机制较劲。
///
/// `@unchecked Sendable` 的理由同上：**只有音频线程碰它**。
final class AudioThreadDiag: @unchecked Sendable {

    /// 累计耗时（纳秒）。
    var totalNanos: Int64 = 0

    /// 累计次数。
    var count = 0
}

/// 回放期间暂停显示时间轴累计的平移量（纳秒）。
///
/// 采集回调在音频线程、回放结束在主线程序列化；用锁包一层，
/// 让音频线程提交分析时间戳时能读到同一个值。
final class CurveTimeShift: @unchecked Sendable {
    private let lock = NSLock()
    private var ns: Int64 = 0

    func get() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return ns
    }

    func set(_ value: Int64) {
        lock.lock()
        ns = max(0, value)
        lock.unlock()
    }
}

/// 采集生命周期代次。
///
/// UI 先改变状态（例如用户按了停止），后台重启任务必须能立刻知道自己
/// 已经过期：否则它稍后启动成功后，会把刚刚停掉的引擎/界面又改回运行中。
/// 代次要在主线程和后台上都能安全读写，所以不放在 `@MainActor` 的属性里。
final class CaptureGeneration: @unchecked Sendable {
    private let lock = NSLock()
    private var value: UInt64 = 0

    func current() -> UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    @discardableResult
    func bump() -> UInt64 {
        lock.lock()
        defer { lock.unlock() }
        value &+= 1
        return value
    }

    func isCurrent(_ generation: UInt64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return value == generation
    }
}
