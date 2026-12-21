import AVFoundation
import XCTest
import PinkVoiceCore

/// 返听（`MonitorPlayer`）的回归测试。
///
/// ## 为什么要有这个用例
///
/// 真机测试发现：**曲线在动，耳机里一点声音都没有**。
///
/// 原因是返听缓冲池被清空了 ——
/// `prepare()` 填满池子，`start()` 又 `pool.removeAll()` 把它全扔掉，
/// 于是 `write` 里「池空 = 丢」那条路把**每一块**都丢了。
/// 而分析走的是原始样本，所以曲线完全不受影响 ——
/// 只有耳朵听得到的东西坏了。
///
/// ## 为什么在模拟器上就能测
///
/// 坏的不是「声音好不好听」，而是「有没有东西被排给播放器」。
/// 那一步（`scheduleBuffer`）跟真机音频硬件无关 ——
/// 池子空着的时候，它**一次都不会被调用**。
final class MonitorPlayerTests: XCTestCase {

    /// 准备 → 开始 → 写一块 → 必须真的排给了播放器。
    func testWriteSchedulesBuffersAfterStart() {
        let engine = AVAudioEngine()
        let monitor = MonitorPlayer(engine: engine)

        // 引擎起来之前先把池子备好（真实流程就是这样）。
        monitor.prepare()
        monitor.start()

        let samples = [Float](repeating: 0.5, count: 2048)
        monitor.write(samples, count: samples.count)

        XCTAssertGreaterThan(
            monitor.scheduledCount,
            0,
            "写进去的数据必须排给播放器 —— 池子空着的话每一块都会被丢掉"
        )
    }

    /// 停止之后重新开始，返听还得能用。
    ///
    /// 插拔耳机就是这条路径：拔掉 → `stop()`，插上 → `start()`。
    /// 如果 `stop()` 把池子清空、`start()` 又不补回去，
    /// 第二次开始监听就永远没声音了。
    func testPoolIsUsableAgainAfterStop() {
        let engine = AVAudioEngine()
        let monitor = MonitorPlayer(engine: engine)
        monitor.prepare()
        monitor.start()
        monitor.stop()

        let before = monitor.scheduledCount
        monitor.start()
        monitor.write([Float](repeating: 0.5, count: 2048), count: 2048)

        XCTAssertGreaterThan(
            monitor.scheduledCount,
            before,
            "停止之后重新开始，返听还得能用（插拔耳机走的就是这条路）"
        )
    }

    /// 没开始返听的时候不排任何东西（省电，也避免误播）。
    func testNothingIsScheduledBeforeStart() {
        let engine = AVAudioEngine()
        let monitor = MonitorPlayer(engine: engine)
        monitor.prepare()

        monitor.write([Float](repeating: 0.5, count: 2048), count: 2048)

        XCTAssertEqual(monitor.scheduledCount, 0, "没开始就不该有声音")
    }

    /// 一次写入超过 8192 帧时，不能按 count 直接越界写固定缓冲，
    /// 也不能因为拆块而把整段检查丢掉。
    func testOversizedBlockIsSplitWithoutCrashing() {
        let engine = AVAudioEngine()
        let monitor = MonitorPlayer(engine: engine)
        monitor.prepare()
        monitor.start()

        let frames = 9600
        monitor.write([Float](repeating: 0.25, count: frames), count: frames)

        XCTAssertGreaterThanOrEqual(
            monitor.scheduledCount,
            2,
            "9600 帧应该被分成多块排给播放器，而不是在 8192 处越界"
        )
    }
}
