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


/// 曲线点的收集器。
final class CurvePointCollector: PitchAnalyzerBridgeCurveListener {

    /// 收集到哪儿。
    let into: UnsafeMutablePointer<[CurvePoint]>

    init(into: UnsafeMutablePointer<[CurvePoint]>) {
        self.into = into
    }

    func onPoint(timeNs: Int64, hz: Double, clarity: Double, rms: Double) {
        // 时间戳**原样保留**（绝对时刻）——
        // 横坐标在绘制的那一刻按帧的时刻现算，
        // 曲线才是匀速滚动的（见 `PitchCurveView`）。
        into.pointee.append(
            CurvePoint(
                hz: hz,
                clarity: clarity,
                rms: rms,
                timeNs: timeNs
            )
        )
    }
}
