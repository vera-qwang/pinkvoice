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
/// 曲线显示时间轴的状态 —— **音频线程写、界面读**。
///
/// ## 为什么单独一个盒子
///
/// 这三样东西是**一起**变、必须**原子**地变的：
///
/// | | 谁写 | 谁读 |
/// |---|---|---|
/// | `shift` | 音频线程（解冻时换新的） | 界面（算横轴右边界） |
/// | `freezeAnchor` | 音频线程（挂起时钉住、解冻后放开） | 界面（冻结时右边界钉住） |
/// | `pendingShiftSource` | 音频线程 + 主线程（都可能是冻结点） | 音频线程 |
///
/// 拆成 @Published 或者几个裸变量都不行：
///
/// - @Published 音频线程写不了；
/// - 裸变量跨线程写就是数据竞争；
/// - 分开更新会出现「换了平移量但还没放开锚点」的中间态 ——
///   那一帧用旧平移量画，曲线会跳一下。
///
/// 所以收拢成一个**带锁的盒子**，并且提供一个**一次做完**的方法
/// （`commitShift`）—— 换平移量、清待接续、放开锚点，**在同一步里**。
final class CurveTimelineBox: @unchecked Sendable {
    private let lock = NSLock()

    /// 显示时间轴的累计平移量（纳秒）。
    private var shiftValue: Int64 = 0

    /// 冻结期间横轴的右边界（纳秒）；−1 = 没冻结。
    private var freezeAnchorValue: Int64 = -1

    /// 待接续的冻结点（显示时刻）；−1 = 没有待接续的。
    private var pendingShiftSourceValue: Int64 = -1

    /// **输出延迟**补偿（纳秒）—— 锁住的值，见模型的 `latchOutputLatency()`。
    private var outputOffsetValue: Int64 = 0

    var shift: Int64 {
        lock.lock(); defer { lock.unlock() }
        return shiftValue
    }

    /// 冻结锚点；nil = 没冻结。
    var freezeAnchor: Int64? {
        lock.lock(); defer { lock.unlock() }
        return freezeAnchorValue >= 0 ? freezeAnchorValue : nil
    }

    var pendingShiftSource: Int64 {
        lock.lock(); defer { lock.unlock() }
        return pendingShiftSourceValue
    }

    /// 输出延迟补偿（纳秒）。
    ///
    /// ## 为什么放在盒子里
    ///
    /// 它是**显示时间轴的一部分**（横轴右边界要减掉它），
    /// 而且**采集线程**（钉冻结点时）也要读 ——
    /// 放主线程的属性上就是数据竞争。
    var outputOffset: Int64 {
        lock.lock(); defer { lock.unlock() }
        return outputOffsetValue
    }

    /// 锁住一个新的输出延迟值。
    func setOutputOffset(_ value: Int64) {
        lock.lock(); defer { lock.unlock() }
        outputOffsetValue = value
    }

    /// 记下待接续的冻结点。
    func setPendingShiftSource(_ value: Int64) {
        lock.lock(); defer { lock.unlock() }
        pendingShiftSourceValue = value
    }

    /// 钉住 / 放开冻结锚点。
    ///
    /// - Parameter value: 钉住用的时刻；nil = 放开。
    func setFreezeAnchor(_ value: Int64?) {
        lock.lock(); defer { lock.unlock() }
        freezeAnchorValue = value ?? -1
    }

    /// 换平移量 —— **一次做完**：换平移量、清待接续、放开冻结锚点。
    ///
    /// 这三件事必须原子：中间态会让界面有一帧用旧平移量画 → 曲线跳一下。
    func commitShift(_ value: Int64) {
        lock.lock(); defer { lock.unlock() }
        shiftValue = max(0, value)
        pendingShiftSourceValue = -1
        freezeAnchorValue = -1
    }

    /// 整体复位（重新开始监听时）。
    func reset() {
        lock.lock(); defer { lock.unlock() }
        shiftValue = 0
        freezeAnchorValue = -1
        pendingShiftSourceValue = -1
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
