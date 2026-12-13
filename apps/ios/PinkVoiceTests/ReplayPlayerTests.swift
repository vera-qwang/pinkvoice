import AVFoundation
import XCTest
import PinkVoiceCore

/// 回放（`ReplayPlayer`）的回归测试。
///
/// ## 最重要的一条：泵送路径不能停播放器
///
/// 真机/模拟器上回放播完时，App 直接 **SIGTRAP**（死锁）：
///
/// ```
/// Thread 3 Crashed (RealtimeMessenger.mServiceQueue —— 音频渲染线程):
///   AVAudioPlayerNodeImpl::StopImpl
///   -[AVAudioPlayerNode stop]
///   ReplayPlayer.stop()          ← 在音频线程上调了 player.stop()
///   ReplayPlayer.pump(frames:)
///   AudioEngine.handle(buffer:)
/// ```
///
/// `player.stop()` 会同步到播放器的命令队列，
/// 而那个队列正等着音频渲染线程 —— 在渲染线程上调用就是死锁。
///
/// 所以 [ReplayPlayer.pump] 播完时**只停数据**，不碰播放器。
/// 这个测试守住这条：泵送到播完，播放器的停止次数**不能增加**。
final class ReplayPlayerTests: XCTestCase {

    /// 造一个回放播放器（真实的 `AVAudioEngine`）。
    private func makePlayer() -> (ReplayPlayer, AVAudioEngine) {
        let engine = AVAudioEngine()
        return (ReplayPlayer(engine: engine), engine)
    }

    /// 录一段声音进去。
    private func record(_ player: ReplayPlayer, frames: Int) {
        var samples = [Float](repeating: 0, count: frames)
        for i in 0..<frames {
            samples[i] = Float(0.3 * sin(2 * .pi * 220 * Double(i) / 48000))
        }
        player.record(samples, count: frames)
    }

    /// 泵送到数据读完。
    ///
    /// - Returns: 泵了多少次。
    private func drain(_ player: ReplayPlayer, chunk: Int = 1024) -> Int {
        var iterations = 0
        while iterations < 10_000 {
            let got = player.pump(frames: chunk)
            if got == 0 { break }
            iterations += 1
        }
        return iterations
    }

    /// 泵送路径**不能**停播放器（死锁的根）。
    ///
    /// 这条测试跑在主线程上，所以就算代码退回到「在 pump 里调 player.stop()」，
    /// 这里也**不会**死锁（死锁只在音频渲染线程上出现）——
    /// 所以要靠「停止次数没有增加」来守住它。
    func testPumpDoesNotStopPlayer() {
        let (player, _) = makePlayer()
        record(player, frames: 4800)
        XCTAssertTrue(player.start(seconds: 1), "应该能开始回放")

        let stopsBefore = player.playerStopCount
        drain(player)

        XCTAssertEqual(
            player.playerStopCount,
            stopsBefore,
            "泵送路径不能停播放器 —— 在音频线程上 stop() 会死锁（SIGTRAP）"
        )
    }

    /// 回放播完自己会结束（界面不能一直显示「■ 停止」）。
    func testReplayEndsWhenDataIsExhausted() {
        let (player, _) = makePlayer()
        record(player, frames: 4800)
        XCTAssertTrue(player.start(seconds: 1), "应该能开始回放")
        XCTAssertTrue(player.isReplayingNow, "刚开始应该是在回放")

        drain(player)

        XCTAssertFalse(
            player.isReplayingNow,
            "数据读完就应该结束回放 —— 否则界面一直显示「停止」，看着像卡住"
        )
    }

    /// 没录到声音就放不了。
    func testCannotReplayWithoutRecording() {
        let (player, _) = makePlayer()
        XCTAssertFalse(player.start(seconds: 10), "没录到声音不该能回放")
        XCTAssertFalse(player.isReplayingNow)
    }

    /// **采集块比缓冲大时不能丢数据**。
    ///
    /// 采集块的大小不保证恒定：模拟器上给的是 4800 帧。
    ///
    /// 以前 `pump` 只排**一块**缓冲，多出来的 704 帧**被悄悄丢掉** ——
    /// 每 100 ms 丢 15%，听起来就是**断断续续**的，
    /// 而且曲线（喂的是完整数据）跟耳朵听到的对不上。
    func testLargeChunkIsSplitAcrossBuffers() {
        let (player, _) = makePlayer()
        let frames = 4800
        record(player, frames: frames)
        XCTAssertTrue(player.start(seconds: 1), "应该能开始回放")

        let got = player.pump(frames: frames)

        XCTAssertEqual(got, frames, "应该读到全部数据")
        XCTAssertEqual(
            player.scheduledFrames,
            frames,
            "排给播放器的帧数必须等于读到的帧数 —— 少排的那部分就是被丢掉的声音"
        )
    }

    /// **一整块采集数据要装进一块缓冲**。
    ///
    /// 缓冲的容量要**比任何可能的采集块都大**：
    /// 装不下就得拆成两块排，池子不够时第二块拿不到 → 丢尾巴 → 断续。
    ///
    /// 实测最大的一块是 4800 帧（模拟器的输入 tap）。
    func testWholeChunkFitsInOneBuffer() {
        let (player, _) = makePlayer()
        let frames = 4800
        record(player, frames: frames)
        XCTAssertTrue(player.start(seconds: 1))

        player.pump(frames: frames)

        XCTAssertEqual(
            player.scheduledBufferCount,
            1,
            "4800 帧应该装进**一块**缓冲 —— 拆成两块就可能丢尾巴（断续）"
        )
    }

    /// **池子要够大**：排出去的那几块要等播完才回来。
    ///
    /// 一块采集数据可能要拆成多块排（缓冲容量不够时），
    /// 每块都得在池子里等着 —— 池子太小就拿不到，
    /// 那块数据就丢了（听起来是断断续续的）。
    func testPoolIsBigEnoughForOneChunk() {
        let (player, _) = makePlayer()
        record(player, frames: 4800)
        XCTAssertTrue(player.start(seconds: 1))

        XCTAssertGreaterThanOrEqual(
            player.poolCount,
            4,
            "池子至少要能同时给出一整块采集数据（拆成两块时也要够）"
        )
    }

    /// 停止之后状态要干净（主线程那条路）。
    func testStopClearsState() {
        let (player, _) = makePlayer()
        record(player, frames: 4800)
        XCTAssertTrue(player.start(seconds: 1))

        player.stop()

        XCTAssertFalse(player.isReplayingNow, "停止之后不该还在回放")
        XCTAssertNil(player.takeReplaySamples(), "停止之后不该还有喂给分析的数据")
    }
}
