import Foundation
import PinkVoiceCore

/// 把共享核心的**回调协议**接到 Swift 的闭包上。
///
/// ## 为什么需要适配器
///
/// Kotlin 的函数类型导出到 Swift 时，参数是**装箱**的 Kotlin 类型
/// （`KotlinLong`、`KotlinInt`……）—— 用起来很别扭。
///
/// 所以共享核心那边把回调定义成**接口**（ObjC protocol，参数是基本类型：
/// `int64_t`、`double`、`int32_t`）。
///
/// 但 Swift 侧用闭包更顺手，所以这里做一层适配。
///
/// ## 为什么是 `class` 不是 `struct`
///
/// Kotlin 的接口导出到 ObjC 是 **class-bound** 的 protocol
/// （ObjC 的 protocol 默认就是类协议），
/// 所以 Swift 侧只能用 `class` conform，`struct` 不行。
///
/// 这层适配很薄，但省掉了每个调用点都写一遍装箱转换的麻烦。

/// 分析域数据的转发器。
final class AnalysisSamplesForwarder: PitchAnalyzerBridgeAnalysisListener {

    /// 要转给谁。
    let handler: (KFloatArray, Int) -> Void

    init(handler: @escaping (KFloatArray, Int) -> Void) {
        self.handler = handler
    }

    func onSamples(samples: KFloatArray, count: Int32) {
        handler(samples, Int(count))
    }
}

/// 曲线点的收集器。
final class CurvePointCollector: PitchAnalyzerBridgeCurveListener {

    /// 窗口的右端（纳秒）—— 用来算「几秒前」。
    let endNs: Int64

    /// 收集到哪儿。
    let into: UnsafeMutablePointer<[CurvePoint]>

    init(endNs: Int64, into: UnsafeMutablePointer<[CurvePoint]>) {
        self.endNs = endNs
        self.into = into
    }

    func onPoint(timeNs: Int64, hz: Double, clarity: Double, rms: Double) {
        into.pointee.append(
            CurvePoint(
                hz: hz,
                secondsAgo: Double(endNs - timeNs) / 1_000_000_000.0
            )
        )
    }
}
